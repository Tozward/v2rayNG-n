package com.v2ray.ang.vm

import android.app.Application
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.lifecycle.viewModelScope
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.enums.TunBackend
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.SettingsChangeManager
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.root.RootManager
import com.v2ray.ang.vm.BaseViewModel
import com.v2ray.ang.util.LogUtil
import kotlinx.coroutines.CoroutineStart
import com.v2ray.ang.util.Utils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class SettingsViewModel internal constructor(
    application: Application,
    private val readAutoCheckUpdate: () -> Boolean,
    private val saveAutoCheckUpdate: (Boolean) -> Unit,
    initialTunBackend: TunBackend = TunBackend.HEV,
    private val saveTunBackend: (TunBackend) -> Unit = { backend ->
        check(MmkvManager.encodeSettings(AppConfig.PREF_TUN_BACKEND, backend.key)) { "Could not save TUN backend" }
        SettingsChangeManager.notifySettingChanged(AppConfig.PREF_TUN_BACKEND)
    }
) : BaseViewModel(application) {

    constructor(application: Application) : this(
        application,
        { MmkvManager.decodeSettingsBool(AppConfig.PREF_AUTO_CHECK_UPDATE, true) },
        { enabled -> MmkvManager.encodeSettings(AppConfig.PREF_AUTO_CHECK_UPDATE, enabled) },
        SettingsManager.getTunBackend()
    )

    private val _autoCheckUpdate = MutableStateFlow(readAutoCheckUpdate())
    val autoCheckUpdate = _autoCheckUpdate.asStateFlow()
    private val autoCheckSaveLock = Mutex()
    private val _tunBackend = MutableStateFlow(TunBackend.fromSettings(initialTunBackend.key, false))
    val tunBackend = _tunBackend.asStateFlow()
    private val _tunBackendSaveError = MutableStateFlow(false)
    val tunBackendSaveError = _tunBackendSaveError.asStateFlow()
    private val tunBackendSaveLock = Mutex()
    private var savedTunBackend = _tunBackend.value
    private var tunBackendSaveJob: Job? = null

    /** The activity result must follow the persisted setting and its restart notification. */
    suspend fun awaitTunBackendSave() {
        do {
            val pending = tunBackendSaveJob
            pending?.join()
        } while (pending !== tunBackendSaveJob)
    }

    fun setTunBackend(backend: TunBackend) {
        val selectedBackend = TunBackend.fromSettings(backend.key, false)
        if (_tunBackend.value == selectedBackend) return
        _tunBackendSaveError.value = false
        _tunBackend.value = selectedBackend
        tunBackendSaveJob = viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            withContext(NonCancellable) {
                tunBackendSaveLock.withLock {
                    withContext(Dispatchers.IO) {
                        val selected = _tunBackend.value
                        try {
                            saveTunBackend(selected)
                            savedTunBackend = selected
                            if (_tunBackend.value == selected) _tunBackendSaveError.value = false
                        } catch (error: Exception) {
                            if (_tunBackend.value == selected) {
                                _tunBackend.value = savedTunBackend
                                _tunBackendSaveError.value = true
                            }
                            LogUtil.e(AppConfig.TAG, "Failed to save VPN TUN backend", error)
                        }
                    }
                }
            }
        }
    }

    fun setAutoCheckUpdate(enabled: Boolean) {
        _autoCheckUpdate.value = enabled
        // A quick Back press must not cancel the setting write.
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            withContext(NonCancellable + Dispatchers.IO) {
                autoCheckSaveLock.withLock { saveAutoCheckUpdate(_autoCheckUpdate.value) }
            }
        }
    }

    private val _systemVpnSettingsAvailable = MutableStateFlow(false)
    val systemVpnSettingsAvailable = _systemVpnSettingsAvailable.asStateFlow()

    suspend fun refreshSystemVpnSettingsAvailability() {
        _systemVpnSettingsAvailable.value = withContext(Dispatchers.IO) {
            // Android exposes the VPN page, not a direct link to the Always-on VPN switch.
            Intent(Settings.ACTION_VPN_SETTINGS).resolveActivity(getApplication<Application>().packageManager) != null
        }
    }

    fun openSystemVpnSettings(context: Context) {
        try {
            context.startActivity(Intent(Settings.ACTION_VPN_SETTINGS))
        } catch (error: ActivityNotFoundException) {
            reportSystemVpnSettingsFailure(error)
        } catch (error: SecurityException) {
            reportSystemVpnSettingsFailure(error)
        }
    }

    fun openModeHelp(context: Context) {
        Utils.openUri(context, AppConfig.APP_WIKI_MODE)
    }

    private fun reportSystemVpnSettingsFailure(error: RuntimeException) {
        LogUtil.e(AppConfig.TAG, "Cannot open system VPN settings", error)
        toastError(R.string.toast_system_vpn_settings_unavailable)
    }

    /**
     * Checks for root access and requests it if necessary.
     * Updates [isLoading] during the process.
     */
    fun checkAndRequestRoot(onSuccess: () -> Unit) {
        launchLoading {
            val hasRoot = withContext(Dispatchers.IO) {
                RootManager.refresh()
            }
            if (hasRoot) {
                onSuccess()
            } else {
                toastError(R.string.toast_root_required)
            }
        }
    }

    /**
     * Validates if the given string is a valid observatory duration.
     * Shows error toast if invalid.
     * @return The trimmed value if valid, null otherwise.
     */
    fun validateObservatoryDuration(value: String): String? {
        val duration = value.trim()
        return if (AppConfig.OBSERVATORY_DURATION_PATTERN.matches(duration)) {
            duration
        } else {
            toastError(R.string.toast_invalid_observatory_duration)
            null
        }
    }

    /**
     * Validates if the given string is a valid observatory sampling value.
     * Shows error toast if invalid.
     * @return The value if valid, null otherwise.
     */
    fun validateObservatorySampling(value: String): String? {
        val sampling = value.trim().toIntOrNull()?.takeIf { it > 0 }
        return if (sampling != null) {
            sampling.toString()
        } else {
            toastError(R.string.toast_invalid_observatory_sampling)
            null
        }
    }
}
