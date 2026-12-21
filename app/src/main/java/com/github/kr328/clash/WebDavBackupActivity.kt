package com.github.kr328.clash

import androidx.appcompat.app.AlertDialog
import com.github.kr328.clash.backup.BackupManager
import com.github.kr328.clash.design.WebDavBackupDesign
import com.github.kr328.clash.util.stopClashService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import java.io.File

class WebDavBackupActivity : BaseActivity<WebDavBackupDesign>() {
    override suspend fun main() {
        val design = WebDavBackupDesign(this)
        setContentDesign(design)

        while (isActive) {
            select<Unit> {
                events.onReceive { }
                design.requests.onReceive {
                    when (it) {
                        WebDavBackupDesign.Request.Test -> design.runAction("测试连接中…") {
                            BackupManager.testConnection(this@WebDavBackupActivity)
                        }
                        WebDavBackupDesign.Request.Backup -> design.runAction("备份中…") {
                            BackupManager.backupNow(this@WebDavBackupActivity)
                        }
                        WebDavBackupDesign.Request.Restore -> design.restore()
                        WebDavBackupDesign.Request.IntervalChanged -> {
                            design.saveConfig()
                            BackupManager.scheduleAutoBackup(this@WebDavBackupActivity)
                        }
                    }
                }
            }
        }
    }

    private fun WebDavBackupDesign.runAction(busyText: String, action: () -> String) {
        saveConfig()
        BackupManager.scheduleAutoBackup(this@WebDavBackupActivity)
        setBusy(true, busyText)
        launch {
            try {
                val result = withContext(Dispatchers.IO) { action() }
                setBusy(false)
                setStatus(result)
                refreshStatusLine(result)
            } catch (e: Exception) {
                setBusy(false)
                setStatus(e.message ?: "失败：${e.javaClass.simpleName}")
            }
        }
    }

    private fun WebDavBackupDesign.refreshStatusLine(result: String) {
        // Keep the action result visible; append last-backup info.
        val current = result
        refreshStatus()
        setStatus(current)
    }

    private fun WebDavBackupDesign.restore() {
        saveConfig()
        BackupManager.scheduleAutoBackup(this@WebDavBackupActivity)
        setBusy(true, "读取远程备份列表…")
        launch {
            try {
                val backups = withContext(Dispatchers.IO) {
                    BackupManager.listRemoteBackups(this@WebDavBackupActivity)
                }
                setBusy(false)
                if (backups.isEmpty()) {
                    setStatus("远程文件夹里没有备份")
                    return@launch
                }
                val names = backups.map { it.name }.toTypedArray()
                AlertDialog.Builder(this@WebDavBackupActivity)
                    .setTitle("选择要恢复的备份")
                    .setItems(names) { _, which ->
                        confirmRestore(names[which])
                    }
                    .setNegativeButton("取消", null)
                    .show()
            } catch (e: Exception) {
                setBusy(false)
                setStatus(e.message ?: "失败：${e.javaClass.simpleName}")
            }
        }
    }

    private fun WebDavBackupDesign.confirmRestore(remoteName: String) {
        setBusy(true, "下载 $remoteName …")
        launch {
            val zip: File
            try {
                zip = withContext(Dispatchers.IO) {
                    BackupManager.downloadBackup(this@WebDavBackupActivity, remoteName)
                }
            } catch (e: Exception) {
                setBusy(false)
                setStatus(e.message ?: "下载失败")
                return@launch
            }
            setBusy(false)
            AlertDialog.Builder(this@WebDavBackupActivity)
                .setTitle("确认恢复")
                .setMessage(
                    "用 $remoteName 覆盖当前全部订阅和设置？\n" +
                        "恢复完成后 App 会自动重启，重启前 Clash 若在运行会自动重新启动。"
                )
                .setPositiveButton("恢复") { _, _ -> doRestore(zip) }
                .setNegativeButton("取消") { _, _ -> zip.delete() }
                .show()
        }
    }

    private fun WebDavBackupDesign.doRestore(zip: File) {
        setBusy(true, "恢复中，完成后自动重启…")
        launch {
            try {
                val wasRunning = clashRunning
                if (wasRunning) {
                    stopClashService()
                    delay(1500)
                }
                withContext(Dispatchers.IO) {
                    BackupManager.restoreFromZip(this@WebDavBackupActivity, zip, wasRunning)
                }
                BackupManager.restartApp(this@WebDavBackupActivity)
            } catch (e: Exception) {
                setBusy(false)
                setStatus("恢复失败：${e.message ?: e.javaClass.simpleName}")
            }
        }
    }
}
