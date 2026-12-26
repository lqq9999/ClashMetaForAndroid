package com.github.kr328.clash

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import com.github.kr328.clash.common.constants.Intents
import com.github.kr328.clash.common.util.intent
import com.github.kr328.clash.common.util.setUUID
import com.github.kr328.clash.common.util.ticker
import com.github.kr328.clash.design.ProfilesDesign
import com.github.kr328.clash.design.ui.ToastDuration
import com.github.kr328.clash.service.model.Profile
import com.github.kr328.clash.util.FallbackProfile
import com.github.kr328.clash.util.withProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import java.util.*
import java.util.concurrent.TimeUnit
import com.github.kr328.clash.design.R

class ProfilesActivity : BaseActivity<ProfilesDesign>() {
    // Profiles an "update all" tap is still waiting on. update()
    // only schedules the download in the worker service and
    // returns at once, so the refresh icon must keep spinning
    // until the worker reports each profile completed/failed --
    // stopping when update() returns (the old behaviour) cleared
    // the animation within milliseconds, before it could be seen.
    private val pendingUpdateAll = mutableSetOf<UUID>()
    private var updateAllTimeout: Job? = null

    override suspend fun main() {
        val design = ProfilesDesign(this)

        setContentDesign(design)

        val ticker = ticker(TimeUnit.MINUTES.toMillis(1))

        while (isActive) {
            select<Unit> {
                events.onReceive {
                    when (it) {
                        Event.ActivityStart, Event.ProfileChanged -> {
                            design.fetch()
                        }
                        else -> Unit
                    }
                }
                design.requests.onReceive {
                    when (it) {
                        ProfilesDesign.Request.Create ->
                            startActivity(NewProfileActivity::class.intent)
                        ProfilesDesign.Request.LocalNodes ->
                            startActivity(LocalNodesActivity::class.intent)
                        ProfilesDesign.Request.FallbackProfile -> {
                            try {
                                FallbackProfile.createFallbackProfile(this@ProfilesActivity)
                                design.showToast(
                                    "已生成内置保底配置，长按它勾选包含额外节点即可使用",
                                    ToastDuration.Long
                                )
                                design.fetch()
                            } catch (e: Exception) {
                                design.showToast(
                                    "生成保底配置失败：${e.message}",
                                    ToastDuration.Long
                                )
                            }
                        }
                        is ProfilesDesign.Request.ExtraNodes ->
                            startActivity(
                                ExtraNodesSelectActivity::class.intent
                                    .setUUID(it.profile.uuid)
                                    .putExtra(Intents.EXTRA_NAME, it.profile.name)
                            )
                        ProfilesDesign.Request.UpdateAll -> {
                            try {
                                val targets = withProfile {
                                    queryAll().filter {
                                        it.imported && it.type != Profile.Type.File
                                    }
                                }

                                if (targets.isEmpty()) {
                                    design.finishUpdateAll()
                                } else {
                                    // Record who we are waiting on
                                    // before scheduling, so a fast
                                    // worker cannot report back
                                    // before it is on the list. The
                                    // icon stops in
                                    // onUpdateAllProfileFinished once
                                    // every target has reported.
                                    pendingUpdateAll.clear()
                                    pendingUpdateAll.addAll(targets.map { it.uuid })

                                    withProfile {
                                        targets.forEach { update(it.uuid) }
                                    }

                                    // Safety net: if a completion
                                    // broadcast is ever missed (worker
                                    // killed, profile deleted mid-
                                    // update), do not spin forever.
                                    updateAllTimeout?.cancel()
                                    updateAllTimeout = launch {
                                        delay(TimeUnit.MINUTES.toMillis(2))

                                        if (pendingUpdateAll.isNotEmpty()) {
                                            pendingUpdateAll.clear()
                                            design.finishUpdateAll()
                                        }
                                    }
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                pendingUpdateAll.clear()
                                updateAllTimeout?.cancel()
                                design.finishUpdateAll()
                            }
                        }
                        is ProfilesDesign.Request.Update ->
                            withProfile { update(it.profile.uuid) }
                        is ProfilesDesign.Request.Delete ->
                            withProfile { delete(it.profile.uuid) }
                        is ProfilesDesign.Request.Edit ->
                            startActivity(PropertiesActivity::class.intent.setUUID(it.profile.uuid))
                        is ProfilesDesign.Request.Active -> {
                            withProfile {
                                if (it.profile.imported)
                                    setActive(it.profile)
                                else
                                    design.requestSave(it.profile)
                            }
                        }
                        is ProfilesDesign.Request.Duplicate -> {
                            val uuid = withProfile { clone(it.profile.uuid) }

                            startActivity(PropertiesActivity::class.intent.setUUID(uuid))
                        }
                        is ProfilesDesign.Request.ShareQrCode ->
                            design.showProfileQrCode(it.profile)
                        is ProfilesDesign.Request.Reorder ->
                            withProfile { reorder(it.uuids) }
                    }
                }
                if (activityStarted) {
                    ticker.onReceive {
                        design.updateElapsed()
                    }
                }
            }
        }
    }

    private suspend fun ProfilesDesign.fetch() {
        withProfile {
            patchProfiles(queryAll())
        }
    }

    // One profile from an "update all" round reported back (success
    // or failure both count: the round is over either way). Stop
    // the refresh icon once none are left.
    private fun onUpdateAllProfileFinished(uuid: UUID?) {
        if (uuid == null)
            return

        if (pendingUpdateAll.remove(uuid) && pendingUpdateAll.isEmpty()) {
            updateAllTimeout?.cancel()
            updateAllTimeout = null

            launch {
                withContext(Dispatchers.Main) {
                    design?.finishUpdateAll()
                }
            }
        }
    }

    override fun onProfileUpdateCompleted(uuid: UUID?) {
        onUpdateAllProfileFinished(uuid)

        if(uuid == null)
            return;
        launch {
            var name: String? = null;
            withProfile {
                name = queryByUUID(uuid)?.name
            }
            design?.showToast(
                getString(R.string.toast_profile_updated_complete, name),
                ToastDuration.Long
            )
        }
    }
    override fun onProfileUpdateFailed(uuid: UUID?, reason: String?) {
        onUpdateAllProfileFinished(uuid)

        if(uuid == null)
            return;
        launch {
            var name: String? = null;
            withProfile {
                name = queryByUUID(uuid)?.name
            }
            design?.showToast(
                getString(R.string.toast_profile_updated_failed, name, reason),
                ToastDuration.Long
            ){
                setAction(R.string.edit) {
                    startActivity(PropertiesActivity::class.intent.setUUID(uuid))
                }
            }
        }
    }
}
