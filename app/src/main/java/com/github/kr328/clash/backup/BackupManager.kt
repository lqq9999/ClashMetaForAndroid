package com.github.kr328.clash.backup

import android.app.ActivityManager
import android.app.AlarmManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Process
import com.github.kr328.clash.MainActivity
import com.github.kr328.clash.design.store.UiStore
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * WebDAV backup/restore of profiles + settings.
 *
 * Backup zip layout:
 *   manifest.json
 *   files/imported/...   files/pending/...
 *   files/clash/override.json   (persist override incl. manual rules,
 *                                chain-proxy and Tailscale settings;
 *                                Tailscale auth key stripped)
 *   databases/profiles{,-wal,-shm}
 *   shared_prefs/<name>.xml   (webdav_password stripped from ui.xml)
 *
 * Restore replaces those in place (with a pre-restore copy for
 * rollback), writes the current WebDAV config back into ui.xml on
 * disk, then restarts the app process automatically: the running
 * processes have the old prefs/DB cached in memory, so only a fresh
 * process reads the restored data consistently.
 */
object BackupManager {
    private const val JOB_ID = 0x5744
    private const val KEEP_DATED = 7
    private val DATED_REGEX = Regex("""cmfa-backup-\d{8}-\d{6}\.zip""")
    private val PREFS_NAMES = listOf("ui", "service", "app", "tips")

    fun isConfigured(store: UiStore): Boolean =
        store.webdavUrl.isNotBlank() &&
            store.webdavUsername.isNotBlank() &&
            store.webdavPassword.isNotBlank()

    private fun client(store: UiStore): WebDavClient =
        WebDavClient(store.webdavUrl, store.webdavUsername, store.webdavPassword, store.webdavFolder)

    fun testConnection(context: Context): String {
        val store = UiStore(context)
        requireConfigured(store)
        val client = client(store)
        client.ensureFolder()
        val count = client.list().count { it.name.endsWith(".zip") }
        return "连接成功，远程文件夹里有 $count 份备份"
    }

    /** Blocking; call on IO. Returns a human-readable result. */
    fun backupNow(context: Context): String {
        val store = UiStore(context)
        requireConfigured(store)
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val datedName = "cmfa-backup-$stamp.zip"
        val zip = File(context.cacheDir, datedName)
        try {
            createBackupZip(context, zip)
            val client = client(store)
            client.ensureFolder()
            client.upload(zip, datedName)
            client.upload(zip, "cmfa-backup-latest.zip")
            pruneOldBackups(client)
            val now = System.currentTimeMillis()
            val result = "备份成功：$datedName"
            store.webdavLastBackupAt = now
            store.webdavLastBackupResult = result
            return result
        } catch (e: Exception) {
            store.webdavLastBackupResult =
                "备份失败：${e.javaClass.simpleName}: ${e.message ?: "无详细信息"}"
            throw e
        } finally {
            zip.delete()
        }
    }

    private fun requireConfigured(store: UiStore) {
        if (!isConfigured(store)) {
            throw WebDavException("先填服务器地址、账号和应用密码")
        }
    }

    private fun pruneOldBackups(client: WebDavClient) {
        try {
            val dated = client.list()
                .filter { DATED_REGEX.matches(it.name) }
                .sortedByDescending { it.name }
            dated.drop(KEEP_DATED).forEach { old ->
                try {
                    client.delete(old.name)
                } catch (e: Exception) {
                    // Pruning failure must not fail the backup.
                }
            }
        } catch (e: Exception) {
            // Same: keep the backup result successful.
        }
    }

    fun listRemoteBackups(context: Context): List<WebDavFile> {
        val store = UiStore(context)
        requireConfigured(store)
        return client(store).list()
            .filter { it.name.endsWith(".zip") }
            .sortedByDescending { it.name }
    }

    fun downloadBackup(context: Context, remoteName: String): File {
        val store = UiStore(context)
        requireConfigured(store)
        val target = File(context.cacheDir, "webdav-restore.zip")
        client(store).download(remoteName, target)
        validateBackupZip(target)
        return target
    }

    fun validateBackupZip(zip: File) {
        ZipFile(zip).use { zipFile ->
            val manifest = zipFile.getEntry("manifest.json")
                ?: throw WebDavException("这不是有效的备份包（缺少 manifest.json）")
            val text = zipFile.getInputStream(manifest)
                .bufferedReader(Charsets.UTF_8).readText()
            val json = try {
                JSONObject(text)
            } catch (e: Exception) {
                throw WebDavException("备份包 manifest 损坏")
            }
            if (json.optString("format") != "cmfa-webdav-backup") {
                throw WebDavException("这不是本 App 的备份包")
            }
            val hasData = zipFile.entries().asSequence().any {
                it.name.startsWith("files/") ||
                    it.name.startsWith("databases/") ||
                    it.name.startsWith("shared_prefs/")
            }
            if (!hasData) throw WebDavException("备份包里没有数据")
        }
    }

    private fun createBackupZip(context: Context, target: File) {
        // Flush prefs to disk first; apply() writes are async.
        for (name in PREFS_NAMES) {
            try {
                context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().commit()
            } catch (e: Exception) {
                // Non-fatal: the on-disk copy is still backed up.
            }
        }

        val dataDir = context.filesDir.parentFile
            ?: throw IOException("找不到 App 数据目录")
        val appVersion = try {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: ""
        } catch (e: Exception) {
            ""
        }
        val manifest = JSONObject()
            .put("format", "cmfa-webdav-backup")
            .put("version", 1)
            .put("createdAt", System.currentTimeMillis())
            .put("appVersion", appVersion)
            .toString()

        target.parentFile?.mkdirs()
        ZipOutputStream(target.outputStream().buffered()).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(manifest.toByteArray(Charsets.UTF_8))
            zip.closeEntry()

            addDirectory(zip, File(context.filesDir, "imported"), "files/imported")
            addDirectory(zip, File(context.filesDir, "pending"), "files/pending")

            // Persist override holds the manual routing rules,
            // chain-proxy settings and Tailscale settings; back it
            // up so a restore does not lose them. The Tailscale
            // auth key is a credential and is stripped, like the
            // WebDAV password below.
            val overrideFile = File(context.filesDir, "clash/override.json")
            if (overrideFile.isFile) {
                val stripped = stripTailscaleAuthKey(
                    overrideFile.readText(Charsets.UTF_8)
                )
                zip.putNextEntry(ZipEntry("files/clash/override.json"))
                zip.write(stripped.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }

            val databases = File(dataDir, "databases")
            for (suffix in listOf("", "-wal", "-shm")) {
                val db = File(databases, "profiles$suffix")
                if (db.isFile) addFile(zip, db, "databases/profiles$suffix")
            }

            val prefsDir = File(dataDir, "shared_prefs")
            prefsDir.listFiles { file -> file.isFile && file.name.endsWith(".xml") }
                ?.forEach { file ->
                    if (file.name == "ui.xml") {
                        // Never put the WebDAV password in the backup.
                        val stripped = stripPrefsString(
                            file.readText(Charsets.UTF_8), "webdav_password"
                        )
                        zip.putNextEntry(ZipEntry("shared_prefs/ui.xml"))
                        zip.write(stripped.toByteArray(Charsets.UTF_8))
                        zip.closeEntry()
                    } else {
                        addFile(zip, file, "shared_prefs/${file.name}")
                    }
                }
        }
    }

    private fun addDirectory(zip: ZipOutputStream, dir: File, prefix: String) {
        if (!dir.isDirectory) return
        dir.walkTopDown().forEach { file ->
            if (file.isFile) {
                val relative = file.relativeTo(dir).path.replace(File.separatorChar, '/')
                addFile(zip, file, "$prefix/$relative")
            }
        }
    }

    private fun addFile(zip: ZipOutputStream, file: File, entryName: String) {
        zip.putNextEntry(ZipEntry(entryName))
        file.inputStream().use { it.copyTo(zip) }
        zip.closeEntry()
    }

    /**
     * Remove clash-for-android.tailscale.auth-key from override
     * JSON. Throws on unparsable input rather than risk putting a
     * credential into the backup zip.
     */
    private fun stripTailscaleAuthKey(json: String): String {
        val root = try {
            JSONObject(json)
        } catch (e: Exception) {
            throw IOException("override.json 解析失败，备份已中止以免泄露 Tailscale auth key")
        }
        root.optJSONObject("clash-for-android")
            ?.optJSONObject("tailscale")
            ?.remove("auth-key")
        return root.toString()
    }

    private fun readTailscaleAuthKey(overrideFile: File): String {
        if (!overrideFile.isFile) return ""
        return try {
            JSONObject(overrideFile.readText(Charsets.UTF_8))
                .optJSONObject("clash-for-android")
                ?.optJSONObject("tailscale")
                ?.optString("auth-key")
                .orEmpty()
        } catch (e: Exception) {
            ""
        }
    }

    private fun injectTailscaleAuthKey(overrideFile: File, authKey: String) {
        if (authKey.isEmpty() || !overrideFile.isFile) return
        try {
            val root = JSONObject(overrideFile.readText(Charsets.UTF_8))
            val app = root.optJSONObject("clash-for-android")
                ?: JSONObject().also { root.put("clash-for-android", it) }
            val tailscale = app.optJSONObject("tailscale")
                ?: JSONObject().also { app.put("tailscale", it) }
            tailscale.put("auth-key", authKey)
            overrideFile.writeText(root.toString(), Charsets.UTF_8)
        } catch (e: Exception) {
            // Non-fatal: the user can re-enter the key in settings.
        }
    }

    private fun stripPrefsString(xml: String, key: String): String =
        xml.replace(
            Regex("""<string name="${Regex.escape(key)}">.*?</string>""", RegexOption.DOT_MATCHES_ALL),
            ""
        )

    /**
     * Replace current data with the backup's. Caller stops Clash
     * first and restarts the process right after (see restartApp).
     * The current WebDAV config is written back into the restored
     * ui.xml on disk, because in-memory prefs would otherwise
     * overwrite the restored file on the next commit.
     */
    fun restoreFromZip(context: Context, zip: File, clashWasRunning: Boolean) {
        validateBackupZip(zip)
        val store = UiStore(context)
        val savedUrl = store.webdavUrl
        val savedUsername = store.webdavUsername
        val savedPassword = store.webdavPassword
        val savedFolder = store.webdavFolder
        val savedInterval = store.webdavAutoIntervalDays

        val dataDir = context.filesDir.parentFile
            ?: throw IOException("找不到 App 数据目录")
        val staging = File(context.cacheDir, "webdav-restore-staging")
        val rollback = File(context.cacheDir, "webdav-pre-restore")
        staging.deleteRecursively()
        rollback.deleteRecursively()
        staging.mkdirs()
        rollback.mkdirs()

        unzipSafely(zip, staging)

        // Targets: staging subdir -> live location.
        val targets = listOf(
            File(staging, "files/imported") to File(context.filesDir, "imported"),
            File(staging, "files/pending") to File(context.filesDir, "pending"),
            File(staging, "databases") to File(dataDir, "databases"),
            File(staging, "shared_prefs") to File(dataDir, "shared_prefs"),
        )

        // Manual routing rules live in the persist override file.
        // Backups made before it was included have no such entry;
        // restoring one of those keeps the current rules instead
        // of clearing them.
        val overrideSource = File(staging, "files/clash/override.json")
        val overrideLive = File(context.filesDir, "clash/override.json")
        val overrideAside = File(rollback, "override.json-clash")

        // Backups never contain the Tailscale auth key; keep this
        // device's key across the restore, like the WebDAV config.
        val savedTailscaleAuthKey = readTailscaleAuthKey(overrideLive)

        var replaced = false
        try {
            // Move live data aside first so a failure can roll back.
            for ((_, live) in targets) {
                if (live.exists()) {
                    val aside = File(rollback, live.name + "-" + live.parentFile?.name)
                    if (!live.renameTo(aside)) {
                        live.copyRecursively(aside, overwrite = true)
                        live.deleteRecursively()
                    }
                }
            }
            if (overrideSource.isFile && overrideLive.exists()) {
                if (!overrideLive.renameTo(overrideAside)) {
                    overrideLive.copyTo(overrideAside, overwrite = true)
                    overrideLive.delete()
                }
            }
            for ((source, live) in targets) {
                if (source.exists()) {
                    live.parentFile?.mkdirs()
                    if (!source.renameTo(live)) {
                        source.copyRecursively(live, overwrite = true)
                    }
                } else {
                    // Backup has no such part: start empty rather
                    // than keeping stale files mixed in.
                    live.mkdirs()
                }
            }
            if (overrideSource.isFile) {
                overrideLive.parentFile?.mkdirs()
                if (!overrideSource.renameTo(overrideLive)) {
                    overrideSource.copyTo(overrideLive, overwrite = true)
                }
                injectTailscaleAuthKey(overrideLive, savedTailscaleAuthKey)
            }
            replaced = true

            // Write current WebDAV config back into restored ui.xml.
            val uiXml = File(File(dataDir, "shared_prefs"), "ui.xml")
            var xml = if (uiXml.isFile) uiXml.readText(Charsets.UTF_8)
            else """<?xml version='1.0' encoding='utf-8' standalone='yes' ?><map></map>"""
            xml = putPrefsString(xml, "webdav_url", savedUrl)
            xml = putPrefsString(xml, "webdav_username", savedUsername)
            xml = putPrefsString(xml, "webdav_password", savedPassword)
            xml = putPrefsString(xml, "webdav_folder", savedFolder)
            xml = putPrefsInt(xml, "webdav_auto_interval_days", savedInterval)
            xml = putPrefsBoolean(xml, "webdav_restart_clash", clashWasRunning)
            uiXml.parentFile?.mkdirs()
            uiXml.writeText(xml, Charsets.UTF_8)
        } catch (e: Exception) {
            if (!replaced) {
                // Roll back whatever was moved aside.
                for ((_, live) in targets) {
                    val aside = File(rollback, live.name + "-" + live.parentFile?.name)
                    if (aside.exists()) {
                        live.deleteRecursively()
                        if (!aside.renameTo(live)) {
                            aside.copyRecursively(live, overwrite = true)
                        }
                    }
                }
                if (overrideAside.exists()) {
                    overrideLive.delete()
                    if (!overrideAside.renameTo(overrideLive)) {
                        overrideAside.copyTo(overrideLive, overwrite = true)
                    }
                }
            }
            throw e
        } finally {
            staging.deleteRecursively()
            rollback.deleteRecursively()
            zip.delete()
        }
    }

    private fun unzipSafely(zip: File, destination: File) {
        val canonicalDestination = destination.canonicalPath
        ZipFile(zip).use { zipFile ->
            for (entry in zipFile.entries()) {
                val out = File(destination, entry.name)
                if (!out.canonicalPath.startsWith(canonicalDestination + File.separator)) {
                    throw WebDavException("备份包路径不安全：${entry.name}")
                }
                if (entry.isDirectory) {
                    out.mkdirs()
                } else {
                    out.parentFile?.mkdirs()
                    zipFile.getInputStream(entry).use { input ->
                        out.outputStream().use { output -> input.copyTo(output) }
                    }
                }
            }
        }
    }

    private fun escapeXml(value: String): String = value
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")

    private fun putPrefsString(xml: String, key: String, value: String): String {
        val stripped = stripPrefsString(xml, key)
        val entry = """<string name="$key">${escapeXml(value)}</string>"""
        return stripped.replace("</map>", "$entry</map>")
    }

    private fun putPrefsInt(xml: String, key: String, value: Int): String {
        val stripped = xml.replace(
            Regex("""<int name="${Regex.escape(key)}" value="-?\d+" ?/>"""), ""
        )
        return stripped.replace("</map>", """<int name="$key" value="$value" /></map>""")
    }

    private fun putPrefsBoolean(xml: String, key: String, value: Boolean): String {
        val stripped = xml.replace(
            Regex("""<boolean name="${Regex.escape(key)}" value="(true|false)" ?/>"""), ""
        )
        return stripped.replace("</map>", """<boolean name="$key" value="$value" /></map>""")
    }

    /**
     * Relaunch MainActivity via AlarmManager, then kill this and the
     * :background process so restored prefs/DB are read fresh.
     */
    fun restartApp(context: Context) {
        val intent = Intent(context, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                PendingIntent.FLAG_IMMUTABLE
            } else {
                0
            }
        val pending = PendingIntent.getActivity(context, 0x5744, intent, flags)
        val alarm = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        alarm.set(AlarmManager.RTC, System.currentTimeMillis() + 400, pending)

        try {
            val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            manager.runningAppProcesses
                ?.filter { it.processName.endsWith(":background") }
                ?.forEach { Process.killProcess(it.pid) }
        } catch (e: Exception) {
            // Background process may already be gone.
        }
        Process.killProcess(Process.myPid())
    }

    /**
     * (Re)schedule the periodic auto-backup job. Scheduling must
     * never break the caller (manual backup, app start), so any
     * failure is swallowed here.
     */
    fun scheduleAutoBackup(context: Context) {
        try {
            scheduleAutoBackupInternal(context)
        } catch (e: Throwable) {
            // Auto-backup is best-effort; manual backup still works.
        }
    }

    private fun scheduleAutoBackupInternal(context: Context) {
        val store = UiStore(context)
        val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
        val days = store.webdavAutoIntervalDays
        if (days <= 0 || !isConfigured(store)) {
            scheduler.cancel(JOB_ID)
            return
        }
        val interval = days * 24L * 60 * 60 * 1000
        val builder = JobInfo.Builder(
            JOB_ID,
            ComponentName(context, WebDavBackupJobService::class.java)
        )
            .setPersisted(true)
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            builder.setPeriodic(interval, 60L * 60 * 1000)
        } else {
            builder.setPeriodic(interval)
        }
        scheduler.schedule(builder.build())
    }

    /** Blocking; call on IO. Backs up once if the interval elapsed. */
    fun backupIfOverdue(context: Context) {
        try {
            backupIfOverdueInternal(context)
        } catch (e: Throwable) {
            // Best-effort catch-up; never break app start.
        }
    }

    private fun backupIfOverdueInternal(context: Context) {
        val store = UiStore(context)
        val days = store.webdavAutoIntervalDays
        if (days <= 0 || !isConfigured(store)) return
        val interval = days * 24L * 60 * 60 * 1000
        if (System.currentTimeMillis() - store.webdavLastBackupAt < interval) return
        try {
            backupNow(context)
        } catch (e: Exception) {
            // Result already recorded in UiStore by backupNow.
        }
    }
}
