package com.github.kr328.clash

import androidx.appcompat.app.AlertDialog
import com.github.kr328.clash.backup.BackupManager
import com.github.kr328.clash.design.WebDavBackupDesign
import com.github.kr328.clash.util.stopClashService
import kotlinx.coroutines.CancellationException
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
                    // Never let a failure here kill main(): that closes
                    // the page and the user just sees it bounce back to
                    // Settings with no explanation.
                    try {
                        when (it) {
                            WebDavBackupDesign.Request.Test -> design.runAction("测试连接") {
                                BackupManager.testConnection(this@WebDavBackupActivity)
                            }
                            WebDavBackupDesign.Request.Backup -> design.runAction("备份") {
                                BackupManager.backupNow(this@WebDavBackupActivity)
                            }
                            WebDavBackupDesign.Request.Restore -> design.restore()
                            WebDavBackupDesign.Request.IntervalChanged -> {
                                design.saveConfig()
                                BackupManager.scheduleAutoBackup(this@WebDavBackupActivity)
                                design.setStatus("自动备份设置已保存")
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        design.reportError("操作", e)
                    }
                }
            }
        }
    }

    private fun WebDavBackupDesign.reportError(action: String, e: Throwable) {
        try {
            setBusy(false)
        } catch (ignored: Throwable) {
            // Status line below is the important part.
        }
        setStatus("$action 失败：${e.javaClass.simpleName}: ${e.message ?: "无详细信息"}")
    }

    private fun WebDavBackupDesign.runAction(actionName: String, action: () -> String) {
        // NOTE: launch must be the activity's MainScope. The design's
        // own scope is Dispatchers.Unconfined, so a bare launch here
        // resumes after withContext(IO) on an IO thread and touching
        // views then throws CalledFromWrongThreadException, crashing
        // the page instead of showing the result/error.
        this@WebDavBackupActivity.launch {
            try {
                saveConfig()
                BackupManager.scheduleAutoBackup(this@WebDavBackupActivity)
                setBusy(true, "$actionName 中…")
                val result = withContext(Dispatchers.IO) { action() }
                setBusy(false)
                refreshStatus()
                setStatus(result)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                reportError(actionName, e)
            }
        }
    }

    private fun WebDavBackupDesign.restore() {
        this@WebDavBackupActivity.launch {
            try {
                saveConfig()
                BackupManager.scheduleAutoBackup(this@WebDavBackupActivity)
                setBusy(true, "读取远程备份列表…")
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
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                reportError("读取备份列表", e)
            }
        }
    }

    private fun WebDavBackupDesign.confirmRestore(remoteName: String) {
        this@WebDavBackupActivity.launch {
            val zip: File
            try {
                setBusy(true, "下载 $remoteName …")
                zip = withContext(Dispatchers.IO) {
                    BackupManager.downloadBackup(this@WebDavBackupActivity, remoteName)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                reportError("下载备份", e)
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
        this@WebDavBackupActivity.launch {
            try {
                setBusy(true, "恢复中，完成后自动重启…")
                val wasRunning = clashRunning
                if (wasRunning) {
                    stopClashService()
                    delay(1500)
                }
                withContext(Dispatchers.IO) {
                    BackupManager.restoreFromZip(this@WebDavBackupActivity, zip, wasRunning)
                }
                BackupManager.restartApp(this@WebDavBackupActivity)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                reportError("恢复", e)
            }
        }
    }
}
