package com.v2ray.ang.vm

import android.app.Application
import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.dto.AppInfo
import com.v2ray.ang.dto.UrlContentRequest
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.SettingsChangeManager
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.ui.mobile.AppSelection
import com.v2ray.ang.util.AppManagerUtil
import com.v2ray.ang.util.HttpUtil
import com.v2ray.ang.util.LogUtil
import com.v2ray.ang.util.Utils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.text.Collator

/**
 * ViewModel for PerAppProxy screen.
 * Holds all UI state and business logic.
 */
class PerAppProxyViewModel internal constructor(
    application: Application,
    private val savedStateHandle: SavedStateHandle,
    private val filterDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val loadAppList: suspend (Context) -> List<AppInfo>
) : BaseViewModel(application) {

    constructor(application: Application, savedStateHandle: SavedStateHandle) :
            this(application, savedStateHandle, loadAppList = AppManagerUtil::loadNetworkAppList)

    // Blacklist (apps to be proxied or bypassed)
    private val _blacklist = MutableStateFlow(loadBlacklist())
    val blacklist: StateFlow<Set<String>> = _blacklist.asStateFlow()

    // UI states
    private data class AppListSnapshot(val apps: List<AppInfo>?, val query: String)

    val searchQuery: StateFlow<String> = savedStateHandle.getStateFlow(SEARCH_QUERY, "")
    private var appListSnapshot = AppListSnapshot(null, searchQuery.value)
    private val _displayedApps = MutableStateFlow<List<AppInfo>>(emptyList())
    val displayedApps: StateFlow<List<AppInfo>> = _displayedApps.asStateFlow()
    private var filterJob: Job? = null
    private var bulkSelectionJob: Job? = null
    private val pendingBulkSelections = mutableSetOf<Job>()

    private val _perAppProxyEnabled = MutableStateFlow(
        MmkvManager.decodeSettingsBool(AppConfig.PREF_PER_APP_PROXY, false)
    )
    val perAppProxyEnabled: StateFlow<Boolean> = _perAppProxyEnabled.asStateFlow()

    private val _bypassApps = MutableStateFlow(
        MmkvManager.decodeSettingsBool(AppConfig.PREF_BYPASS_APPS, false)
    )
    val bypassApps: StateFlow<Boolean> = _bypassApps.asStateFlow()

    private var isAppListLoading = false

    // Blacklist operations
    fun toggle(packageName: String) {
        cancelBulkSelections()
        val currentSelection = _blacklist.value
        val newSelection = if (packageName in currentSelection) {
            currentSelection - packageName
        } else {
            currentSelection + packageName
        }
        replaceBlacklist(newSelection)
        SettingsChangeManager.makeRestartService()
    }

    private fun loadBlacklist(): Set<String> {
        return MmkvManager.decodeSettingsStringSet(AppConfig.PREF_PER_APP_PROXY_SET)?.toSet() ?: emptySet()
    }

    private fun replaceBlacklist(newBlacklist: Set<String>) {
        if (newBlacklist == _blacklist.value) return

        _blacklist.value = newBlacklist
        MmkvManager.encodeSettings(AppConfig.PREF_PER_APP_PROXY_SET, newBlacklist.toMutableSet())
    }

    // Per‑app proxy switch
    fun setPerAppProxyEnabled(enabled: Boolean) {
        if (_perAppProxyEnabled.value != enabled) {
            _perAppProxyEnabled.value = enabled
            MmkvManager.encodeSettings(AppConfig.PREF_PER_APP_PROXY, enabled)
        }
    }

    fun setBypassAppsEnabled(enabled: Boolean) {
        if (_bypassApps.value != enabled) {
            _bypassApps.value = enabled
            MmkvManager.encodeSettings(AppConfig.PREF_BYPASS_APPS, enabled)
        }
    }

    // Load and filter apps
    fun loadApps(context: Context = getApplication<Application>()) {
        val applicationContext = context.applicationContext
        if (appListSnapshot.apps != null || isAppListLoading) return

        isAppListLoading = true
        launchLoading {
            try {
                val list = withContext(Dispatchers.IO) {
                    loadAppList(applicationContext)
                }
                val selectedPackages = _blacklist.value
                val sorted = withContext(Dispatchers.Default) {
                    sortApps(list, selectedPackages)
                }
                updateAppList(appListSnapshot.copy(apps = sorted))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LogUtil.e(AppConfig.ANG_PACKAGE, "Error loading apps", e)
            } finally {
                isAppListLoading = false
            }
        }
    }

    fun filterApps(query: String) {
        savedStateHandle[SEARCH_QUERY] = query
        updateAppList(appListSnapshot.copy(query = query))
    }

    private fun updateAppList(snapshot: AppListSnapshot) {
        // Keep the loaded list and current input in one main-thread snapshot.
        // Independent combine collectors can otherwise pair a new list with an
        // older query, briefly displaying apps excluded by already-entered input.
        appListSnapshot = snapshot
        filterJob?.cancel()
        filterJob = viewModelScope.launch {
            val filtered = withContext(filterDispatcher) { applyFilter(snapshot.apps.orEmpty(), snapshot.query) }
            // A completed older Default task must not replace a newer request.
            if (appListSnapshot === snapshot) _displayedApps.value = filtered
        }
    }

    private fun applyFilter(apps: List<AppInfo>, query: String): List<AppInfo> {
        if (query.isEmpty()) return apps

        return apps.filter {
            it.appName.contains(query, ignoreCase = true) ||
                    it.packageName.contains(query, ignoreCase = true)
        }
    }

    private fun sortApps(apps: List<AppInfo>, selectedPackages: Set<String>): List<AppInfo> {
        val collator = Collator.getInstance()
        return apps.sortedWith { p1, p2 ->
            val s1 = p1.packageName in selectedPackages
            val s2 = p2.packageName in selectedPackages
            when {
                s1 && !s2 -> -1
                !s1 && s2 -> 1
                p1.isSystemApp && !p2.isSystemApp -> 1
                !p1.isSystemApp && p2.isSystemApp -> -1
                else -> collator.compare(p1.appName, p2.appName)
            }
        }
    }

    // Bulk actions
    fun selectAll() = enqueueBulkSelection(invert = false)

    fun invertSelection() = enqueueBulkSelection(invert = true)

    private fun enqueueBulkSelection(invert: Boolean) {
        val snapshot = appListSnapshot
        val previous = bulkSelectionJob
        lateinit var operation: Job
        operation = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                // Preserve click order while each operation retains its own query.
                previous?.join()
                val packageNames = withContext(filterDispatcher) {
                    applyFilter(snapshot.apps.orEmpty(), snapshot.query).map { it.packageName }
                }
                val currentSelection = _blacklist.value
                val newSelection = if (invert) {
                    AppSelection.invert(currentSelection, packageNames)
                } else {
                    val allSelected = packageNames.all { it in currentSelection }
                    currentSelection.toMutableSet().apply {
                        if (allSelected) removeAll(packageNames.toSet()) else addAll(packageNames)
                    }
                }
                replaceBlacklist(newSelection)
                enablePerAppProxyAndRestart()
            } finally {
                pendingBulkSelections.remove(operation)
                if (bulkSelectionJob === operation) bulkSelectionJob = null
            }
        }
        pendingBulkSelections.add(operation)
        bulkSelectionJob = operation
        operation.start()
    }

    private fun cancelBulkSelections() {
        val pending = pendingBulkSelections.toList()
        pendingBulkSelections.clear()
        bulkSelectionJob = null
        pending.forEach { it.cancel() }
    }

    fun selectProxyAppAuto() {
        launchLoading {
            val url = AppConfig.ANDROID_PACKAGE_NAME_LIST_URL
            var content = withContext(Dispatchers.IO) {
                HttpUtil.getUrlContent(
                    UrlContentRequest(
                        url = url,
                        timeout = 5000
                    )
                )
            }
            if (content.isNullOrEmpty()) {
                val proxyUsername = SettingsManager.getSocksUsername()
                val proxyPassword = SettingsManager.getSocksPassword()
                val httpPort = SettingsManager.getHttpPort()
                content = withContext(Dispatchers.IO) {
                    HttpUtil.getUrlContent(
                        UrlContentRequest(
                            url = url,
                            timeout = 5000,
                            httpPort = httpPort,
                            proxyUsername = proxyUsername,
                            proxyPassword = proxyPassword
                        )
                    )
                } ?: ""
            }
            val success = applyProxyAppList(
                content = content,
                forceGoogleApps = true
            )
            if (success) {
                enablePerAppProxyAndRestart()
            }
        }
    }

    fun importProxyApp() {
        val content = Utils.getClipboard(app)
        if (content.isNullOrEmpty()) return

        launchLoading {
            val success = applyProxyAppList(
                content = content,
                forceGoogleApps = false
            )
            if (success) {
                enablePerAppProxyAndRestart()
            }
        }
    }

    fun exportProxyApp() {
        val export = buildString {
            append(_bypassApps.value)
            _blacklist.value.forEach { packageName ->
                append(System.lineSeparator())
                append(packageName)
            }
        }
        Utils.setClipboard(app, export)
        toastSuccess(R.string.toast_success)
    }

    private suspend fun applyProxyAppList(content: String, forceGoogleApps: Boolean): Boolean {
        val installedApps = appListSnapshot.apps ?: return false

        try {
            val proxyAppList = if (content.isEmpty()) {
                withContext(Dispatchers.IO) {
                    Utils.readTextFromAssets(app, "proxy_package_name")
                }
            } else content
            if (proxyAppList.isNullOrEmpty()) return false

            val bypassApps = _bypassApps.value
            val newBlacklist = withContext(Dispatchers.Default) {
                AppSelection.fromProxyList(
                    packageNames = installedApps.map { it.packageName },
                    proxyAppList = proxyAppList,
                    bypassApps = bypassApps,
                    forceGoogleApps = forceGoogleApps
                )
            }
            cancelBulkSelections()
            replaceBlacklist(newBlacklist)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Error selecting proxy app", e)
            return false
        }
        return true
    }

    private fun enablePerAppProxyAndRestart() {
        setPerAppProxyEnabled(true)
        SettingsChangeManager.makeRestartService()
    }

    private companion object {
        const val SEARCH_QUERY = "per_app_search_query"
    }
}
