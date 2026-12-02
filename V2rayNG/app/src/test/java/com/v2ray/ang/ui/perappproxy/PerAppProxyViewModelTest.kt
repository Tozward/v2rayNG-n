package com.v2ray.ang.ui.perappproxy

import com.v2ray.ang.vm.PerAppProxyViewModel
import android.app.Application
import android.content.Context
import android.util.Log
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import com.tencent.mmkv.MMKV
import com.v2ray.ang.dto.AppInfo
import com.v2ray.ang.handler.SettingsChangeManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.yield
import kotlin.coroutines.CoroutineContext
import java.util.concurrent.ConcurrentLinkedDeque
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mockStatic
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.util.concurrent.Executors

@OptIn(ExperimentalCoroutinesApi::class)
class PerAppProxyViewModelTest {
    private val mainDispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val models = mutableListOf<PerAppProxyViewModel>()

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(mainDispatcher)
    }

    @AfterEach
    fun tearDown() {
        try {
            val jobs = models.map { checkNotNull(it.viewModelScope.coroutineContext[Job]) }
            ViewModelStore().apply {
                models.forEachIndexed { index, model -> put("per-app-$index", model) }
                clear()
            }
            // Owned filtering and bulk tasks must stop before replacing their Main dispatcher.
            runBlocking { withTimeout(5_000) { jobs.joinAll() } }
        } finally {
            try { Dispatchers.resetMain() } finally { mainDispatcher.close() }
        }
    }

    @Test
    fun queryEnteredBeforeLoadingFinishesFiltersTheFirstPublishedList() = runBlocking(mainDispatcher) {
        withSettingsStorage {
            val pendingApps = CompletableDeferred<List<AppInfo>>()
            val savedState = SavedStateHandle()
            val model = PerAppProxyViewModel(mock<Application>(), savedState) { pendingApps.await() }
                .also { models.add(it) }
            val context = appContext()
            val emissions = mutableListOf<List<AppInfo>>()
            val observer = launch { model.displayedApps.collect { emissions.add(it) } }

            assertTrue(model.displayedApps.value.isEmpty())
            model.loadApps(context)
            withTimeout(5_000) { model.isLoading.first { it } }
            model.filterApps("stale")
            model.filterApps("target")
            pendingApps.complete(sampleApps())

            val matching = withTimeout(5_000) {
                model.displayedApps.first { it.size == 1 && it.single().packageName == "com.example.target" }
            }
            assertEquals("Target App", matching.single().appName)
            assertEquals("target", model.searchQuery.value)
            assertEquals("target", savedState.get<String>("per_app_search_query"))
            assertFalse(emissions.any { it.size == 2 })

            model.selectAll()
            withTimeout(5_000) { model.blacklist.first { it == setOf("com.example.target") } }
            model.invertSelection()
            withTimeout(5_000) { model.blacklist.first { it.isEmpty() } }
            SettingsChangeManager.consumeRestartService()

            model.filterApps("com.example.other")
            assertEquals("com.example.other", withTimeout(5_000) {
                model.displayedApps.first { it.size == 1 && it.single().packageName == "com.example.other" }
            }.single().packageName)

            model.filterApps("missing")
            withTimeout(5_000) { model.displayedApps.first { it.isEmpty() } }
            model.filterApps("")
            assertEquals(2, withTimeout(5_000) { model.displayedApps.first { it.size == 2 } }.size)
            observer.cancel()
        }
    }

    @Test
    fun savedQueryFiltersAfterViewModelRecreation() = runBlocking(mainDispatcher) {
        withSettingsStorage {
            val savedState = SavedStateHandle(mapOf("per_app_search_query" to "target"))
            val model = PerAppProxyViewModel(mock<Application>(), savedState) { sampleApps() }
                .also { models.add(it) }

            assertEquals("target", model.searchQuery.value)
            model.loadApps(appContext())
            assertEquals(
                "com.example.target",
                withTimeout(5_000) {
                    model.displayedApps.first { it.size == 1 }
                }.single().packageName
            )
        }
    }

    @Test
    fun bulkActionsUseTheCurrentQueryBeforeAsyncFilteringPublishes() = runBlocking(mainDispatcher) {
        withSettingsStorage {
            val model = PerAppProxyViewModel(mock<Application>(), SavedStateHandle()) { sampleApps() }
                .also { models.add(it) }
            model.loadApps(appContext())
            withTimeout(5_000) { model.displayedApps.first { it.size == 2 } }

            model.filterApps("target")
            model.selectAll()
            withTimeout(5_000) { model.blacklist.first { it == setOf("com.example.target") } }

            model.filterApps("other")
            model.invertSelection()
            withTimeout(5_000) { model.blacklist.first { it == setOf("com.example.target", "com.example.other") } }
            SettingsChangeManager.consumeRestartService()
        }
    }

    @Test
    fun consecutiveBulkClicksApplyInOrderUsingEachCapturedQuery() = runBlocking(mainDispatcher) {
        withSettingsStorage {
            val model = PerAppProxyViewModel(mock<Application>(), SavedStateHandle()) { sampleApps() }
                .also { models.add(it) }
            model.loadApps(appContext())
            withTimeout(5_000) { model.displayedApps.first { it.size == 2 } }
            model.selectAll()
            model.filterApps("target")
            model.invertSelection()
            val operations = checkNotNull(model.viewModelScope.coroutineContext[Job]).children.toList()
            withTimeout(5_000) { operations.joinAll() }
            assertEquals(setOf("com.example.other"), model.blacklist.value)
            SettingsChangeManager.consumeRestartService()
        }
    }

    @Test
    fun failedLoadKeepsTheListEmptyAndAllowsRetry() = runBlocking(mainDispatcher) {
        withSettingsStorage {
            mockStatic(Log::class.java).use {
                var attempts = 0
                val loadStarted = CompletableDeferred<Unit>()
                val failLoad = CompletableDeferred<Unit>()
                val model = PerAppProxyViewModel(mock<Application>(), SavedStateHandle()) {
                    if (attempts++ == 0) {
                        loadStarted.complete(Unit)
                        failLoad.await()
                        throw IllegalStateException("package scan failed")
                    }
                    sampleApps()
                }.also { models.add(it) }
                val context = appContext()

                model.loadApps(context)
                withTimeout(5_000) { loadStarted.await() }
                assertTrue(model.isLoading.value)
                failLoad.complete(Unit)
                withTimeout(5_000) { model.isLoading.first { !it } }
                assertTrue(model.displayedApps.value.isEmpty())

                model.loadApps(context)
                assertEquals(2, withTimeout(5_000) { model.displayedApps.first { it.size == 2 } }.size)
            }
        }
    }

    @Test
    fun outOfOrderFilterTasksNeverPublishAnEarlierQueryWithTheNewList() = runBlocking(mainDispatcher) {
        withSettingsStorage {
            val filters = ReverseQueuedDispatcher()
            val loadEntered = CompletableDeferred<Unit>()
            val pendingApps = CompletableDeferred<List<AppInfo>>()
            val saved = SavedStateHandle()
            val model = PerAppProxyViewModel(mock<Application>(), saved, filters) {
                loadEntered.complete(Unit)
                pendingApps.await()
            }.also { models.add(it) }
            val owner = checkNotNull(model.viewModelScope.coroutineContext[Job])
            val emissions = mutableListOf<List<AppInfo>>()
            val observer = launch(start = CoroutineStart.UNDISPATCHED) {
                model.displayedApps.collect { emissions.add(it) }
            }
            suspend fun drainNewestFirst() {
                // Let viewModelScope enqueue its Default work first.
                yield()
                var remaining = 1000
                while (filters.runNewest()) {
                    check(--remaining > 0) { "filter dispatcher did not drain" }
                    yield()
                }
                yield()
            }
            try {
                model.loadApps(appContext())
                withTimeout(5_000) { loadEntered.await() }
                // The query update and completed scan both queue filtering work.
                // Process them newest-first to force the old pending request to
                // resume after the request for the already-entered target query.
                model.filterApps("stale")
                model.filterApps("target")
                pendingApps.complete(sampleApps())
                withTimeout(5_000) { model.isLoading.first { !it } }
                drainNewestFirst()
                assertEquals(listOf("com.example.target"), model.displayedApps.value.map { it.packageName })
                assertFalse(emissions.any { apps -> apps.any { it.packageName != "com.example.target" } })
                assertEquals("target", saved.get<String>("per_app_search_query"))

                // A later query must also win while an earlier filter is queued.
                model.filterApps("")
                model.filterApps("other")
                model.selectAll()
                // Changing the visible query after the click must not retarget
                // the already queued bulk operation to the newer query.
                model.filterApps("target")
                drainNewestFirst()
                assertEquals(setOf("com.example.other"), model.blacklist.value)
                assertEquals(listOf("com.example.target"), model.displayedApps.value.map { it.packageName })

                // A pending select-all would clear this newer single selection
                // if it were allowed to apply after the user's toggle.
                model.filterApps("")
                model.selectAll()
                yield()
                model.toggle("com.example.target")
                drainNewestFirst()
                assertEquals(setOf("com.example.target", "com.example.other"), model.blacklist.value)
                SettingsChangeManager.consumeRestartService()
            } finally {
                observer.cancelAndJoin()
                ViewModelStore().apply { put("queued-filter", model); clear() }
                drainNewestFirst()
                withTimeout(5_000) { owner.join() }
                models.remove(model)
            }
        }
    }

    private class ReverseQueuedDispatcher : CoroutineDispatcher() {
        private val tasks = ConcurrentLinkedDeque<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) { tasks.addLast(block) }
        fun runNewest(): Boolean {
            val task = tasks.pollLast() ?: return false
            task.run()
            return true
        }
    }

    private fun appContext(): Context = mock<Context>().also {
        whenever(it.applicationContext).thenReturn(it)
    }

    private fun sampleApps() = listOf(
        AppInfo("Target App", "com.example.target", false, 0),
        AppInfo("Other App", "com.example.other", false, 0)
    )

    private inline fun withSettingsStorage(block: () -> Unit) {
        val settings = mock<MMKV>()
        mockStatic(MMKV::class.java).use { staticMock ->
            staticMock.`when`<MMKV> { MMKV.mmkvWithID("SETTING", MMKV.MULTI_PROCESS_MODE) }
                .thenReturn(settings)
            block()
        }
    }
}
