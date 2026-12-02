package com.v2ray.ang.ui.settings

import com.v2ray.ang.ui.mobile.SettingsActivity
import com.v2ray.ang.ui.tv.settings.TvSettingsActivity
import android.app.Activity
import android.content.Intent
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assert
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.v2ray.ang.dto.entities.AssetUrlCache
import com.v2ray.ang.dto.entities.AssetUrlItem
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.ui.mobile.UserAssetActivity
import com.v2ray.ang.ui.mobile.UserAssetScreen
import com.v2ray.ang.ui.mobile.server.ServerVlessActivity
import com.v2ray.ang.ui.mobile.server.ProfileEditorResult
import com.v2ray.ang.vm.UserAssetUiState
import org.junit.Assert.assertEquals
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.handler.MmkvManager
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** UI interaction checks restricted to disposable CI emulators. */
@RunWith(AndroidJUnit4::class)
class SettingsBackendUiTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val automation get() = instrumentation.uiAutomation
    private val title get() = context.getString(R.string.title_pref_tun_backend)
    private val labels get() = listOf(R.string.tun_backend_xray, R.string.tun_backend_hev,
        R.string.tun_backend_sing_native).map(context::getString)
    private val radio = hasClickAction() and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton)

    @Test
    fun backendChoicesSupportTouchKeyboardDpadAndPersistence() {
        requireSafeUiTarget()
        for (activity in listOf(SettingsActivity::class.java, TvSettingsActivity::class.java)) {
            MmkvManager.encodeSettings(AppConfig.PREF_MODE, AppConfig.VPN)
            MmkvManager.encodeSettings(AppConfig.PREF_ROOT_MODE_ENABLE, false)
            MmkvManager.encodeSettings(AppConfig.PREF_AUTO_CHECK_UPDATE, false)
            MmkvManager.encodeSettings(AppConfig.PREF_TUN_BACKEND, "sing")
            assertTrue("native label must be final", !labels[2].contains("experiment", ignoreCase = true))

            withSettings(activity) {
                openChoices()
                assertChoices(labels[2])
                touchHev()
                openChoices()
                option(labels[0]).performTouchInput { click() }
                awaitSaved("xray")
                openChoices()
                touchHev()
                openChoices()
                activateKey(KeyEvent.KEYCODE_ENTER, InputDevice.SOURCE_KEYBOARD)
                awaitSaved("sing_native")
                touchHevAfterOpening()
                openChoices()
                activateKey(KeyEvent.KEYCODE_SPACE, InputDevice.SOURCE_KEYBOARD)
                awaitSaved("sing_native")
                touchHevAfterOpening()
                openChoices()
                activateKey(KeyEvent.KEYCODE_DPAD_CENTER, InputDevice.SOURCE_DPAD)
                awaitSaved("sing_native")
            }
            withSettings(activity) {
                row().performScrollTo().assertIsDisplayed().assertTextContains(labels[2])
                openChoices()
                assertChoices(labels[2])
                instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            }
        }
        report("Not run: TalkBack speech, announcements and spoken focus order; Compose semantics inspected only")
    }

    private fun isIsolatedAudit() =
        Regex("""com\.v2ray\.ang\.audit(?:\.r[0-9]+)?""").matches(context.packageName) &&
            InstrumentationRegistry.getArguments().getString("deviceAudit") == "true"

    private fun requireSafeUiTarget(auditOnly: Boolean = false) {
        val emulator = context.packageName == "com.v2ray.ang" &&
            InstrumentationRegistry.getArguments().getString("deviceAudit") != "true" &&
            (Build.HARDWARE == "ranchu" || Build.HARDWARE.startsWith("goldfish"))
        require(isIsolatedAudit() || (!auditOnly && emulator)) {
            "UI audit requires a strict isolated package with deviceAudit=true, or the disposable CI emulator"
        }
    }

    @Test
    fun isolatedTestpreSaveReopenRecreateAndIme() {
        requireSafeUiTarget(auditOnly = true)
        MmkvManager.encodeSettings(AppConfig.PREF_AUTO_CHECK_UPDATE, false)
        val guid = MmkvManager.encodeServerConfig("", ProfileItem.create(EConfigType.VLESS).apply {
            remarks = "Isolated testpre editor audit"
            server = "127.0.0.1"
            serverPort = "443"
            password = "00000000-0000-0000-0000-000000000001"
            method = "none"
            flow = "xtls-rprx-vision"
            security = "reality"
            testpre = 5
        })
        fun editor() = launchAuditActivity<ServerVlessActivity>(
            Intent(context, ServerVlessActivity::class.java).putExtra("guid", guid).putExtra("isRunning", false)
        )
        fun field(label: Int) = compose.onNode(hasSetTextAction() and hasText(context.getString(label)))
        fun save() = compose.onNodeWithContentDescription(context.getString(R.string.acc_save))
        try {
            editor().use { scenario ->
                field(R.string.server_lab_testpre).performScrollTo().assertTextContains("5")
                    .performClick().performTextReplacement("16")
                scenario.recreate()
                awaitComposeRoots(scenario, "testpre_recreated", guid)
                field(R.string.server_lab_testpre).performScrollTo().assertTextContains("16")
                field(R.string.server_lab_remarks).performScrollTo().performClick()
                field(R.string.server_lab_mldsa65_verify).performScrollTo().performClick()
                compose.waitUntil(timeoutMillis = 8000) {
                    var visible = false
                    scenario.onActivity { activity ->
                        visible = ViewCompat.getRootWindowInsets(activity.window.decorView)
                            ?.isVisible(WindowInsetsCompat.Type.ime()) == true
                    }
                    visible
                }
                save().assertIsDisplayed().performClick()
                compose.waitUntil(timeoutMillis = 8000) { MmkvManager.decodeServerConfig(guid)?.testpre == 16 }
                assertSavedProfileResult(scenario, guid)
            }
            editor().use { scenario ->
                field(R.string.server_lab_testpre).performScrollTo().assertTextContains("16")
                    .performClick().performTextReplacement("17")
                save().performClick()
                field(R.string.server_lab_testpre).assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Error))
                assertEquals("invalid testpre must not replace the saved value", 16, MmkvManager.decodeServerConfig(guid)?.testpre)
                field(R.string.server_lab_testpre).performTextReplacement("0")
                save().performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
                injectKey(KeyEvent.KEYCODE_DPAD_CENTER, InputDevice.SOURCE_DPAD)
                compose.waitUntil(timeoutMillis = 8000) {
                    MmkvManager.decodeServerConfig(guid)?.let { it.testpre == null } == true
                }
                assertSavedProfileResult(scenario, guid)
            }
            editor().use { scenario ->
                field(R.string.server_lab_testpre).performScrollTo()
                    .assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("")))
                assertEquals(null, MmkvManager.decodeServerConfig(guid)?.testpre)
                field(R.string.server_lab_testpre).performClick().performTextReplacement("5")
                save().performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
                injectKey(KeyEvent.KEYCODE_ENTER, InputDevice.SOURCE_KEYBOARD)
                compose.waitUntil(timeoutMillis = 8000) { MmkvManager.decodeServerConfig(guid)?.testpre == 5 }
                assertSavedProfileResult(scenario, guid)
            }
            editor().use { field(R.string.server_lab_testpre).performScrollTo().assertTextContains("5") }
            report("UI_TESTPRE guid=synthetic save=16 invalid=17 disabled=0 restored=5 reopened=true recreated=true ime_save=true activation=touch,dpad,enter")
        } finally {
            MmkvManager.removeServer(guid)
        }
    }

    @Test
    fun isolatedParallelAssetProgressShowsTwoRows() {
        requireSafeUiTarget(auditOnly = true)
        MmkvManager.encodeSettings(AppConfig.PREF_AUTO_CHECK_UPDATE, false)
        val rows = listOf(
            AssetUrlCache("ui-a", AssetUrlItem("audit-a.dat", "https://example.invalid/a")),
            AssetUrlCache("ui-b", AssetUrlItem("audit-b.dat", "https://example.invalid/b"))
        )
        val state = mutableStateOf(UserAssetUiState(assets = rows,
            downloadingItem = "audit-a.dat", downloadingAssetIds = setOf("ui-a", "ui-b")))
        val progress = SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo)
        launchAuditActivity<UserAssetActivity>(Intent(context, UserAssetActivity::class.java)).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    MaterialTheme {
                        UserAssetScreen(state.value, false, "fixture", listOf("fixture"), {}, {}, {}, {}, {}, {}, {}, { _, _ -> })
                    }
                }
            }
            compose.onAllNodes(progress).assertCountEquals(2)
            compose.onAllNodes(progress)[0].assertIsDisplayed()
            compose.onAllNodes(progress)[1].assertIsDisplayed()
            scenario.onActivity { state.value = state.value.copy(assets = rows.reversed()) }
            compose.onAllNodes(progress).assertCountEquals(2)
            scenario.onActivity {
                state.value = state.value.copy(downloadingAssetIds = setOf("ui-b"), downloadingItem = "audit-b.dat")
            }
            compose.onAllNodes(progress).assertCountEquals(1)
            scenario.onActivity { state.value = state.value.copy(downloadingAssetIds = emptySet(), downloadingItem = null) }
            compose.onAllNodes(progress).assertCountEquals(0)
        }
        report("UI_ASSET_PROGRESS concurrent=2 reorder=preserved completion=1,0")
    }

    private fun <A : Activity> launchAuditActivity(intent: Intent): ActivityScenario<A> {
        require(intent.component?.packageName == context.packageName) { "UI audit must launch its own target package" }
        // The result-launch path starts the non-exported target from a foreground
        // BootstrapActivity. Direct launch forces NEW_TASK/CLEAR_TASK and can wait
        // forever in startActivitySync after an OEM background-start abort.
        val scenario = ActivityScenario.launchActivityForResult<A>(intent)
        try {
            awaitComposeRoots(scenario, intent.component?.className.orEmpty(), intent.getStringExtra("guid"))
            return scenario
        } catch (failure: Throwable) {
            runCatching { scenario.close() }.onFailure(failure::addSuppressed)
            throw failure
        }
    }

    private fun <A : Activity> awaitComposeRoots(
        scenario: ActivityScenario<A>, phase: String, expectedGuid: String? = null
    ) {
        reportActivityWindow(scenario, "${phase}_before_roots", expectedGuid)
        try {
            val root = SemanticsMatcher("Compose root") { it.parent == null }
            compose.waitUntil(timeoutMillis = 10_000) {
                compose.onAllNodes(root, useUnmergedTree = true)
                    .fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
            }
        } catch (failure: Throwable) {
            // Record this before closing the scenario: Home after cleanup says
            // nothing about whether the target window was attached at failure.
            reportActivityWindow(scenario, "${phase}_roots_failed", expectedGuid)
            throw failure
        }
    }

    private fun <A : Activity> reportActivityWindow(
        scenario: ActivityScenario<A>, phase: String, expectedGuid: String?
    ) {
        val state = scenario.state
        runCatching {
            scenario.onActivity { activity ->
                val decor = activity.window.decorView
                val guidMatches = expectedGuid == null || activity.intent.getStringExtra("guid") == expectedGuid
                report("UI_WINDOW phase=$phase lifecycle=$state finishing=${activity.isFinishing} " +
                    "destroyed=${activity.isDestroyed} attached=${decor.isAttachedToWindow} " +
                    "window_focus=${decor.hasWindowFocus()} width=${decor.width} height=${decor.height} " +
                    "guid_matches=$guidMatches")
            }
        }.onFailure { report("UI_WINDOW phase=$phase lifecycle=$state unavailable=${it.javaClass.simpleName}") }
    }

    private fun assertSavedProfileResult(scenario: ActivityScenario<ServerVlessActivity>, guid: String) {
        val result = scenario.result
        assertEquals(Activity.RESULT_OK, result.resultCode)
        val data = checkNotNull(result.resultData) { "Saved editor result must include data" }
        assertEquals(ProfileEditorResult.ACTION_SAVED, data.getStringExtra(ProfileEditorResult.EXTRA_ACTION))
        assertEquals(guid, data.getStringExtra(ProfileEditorResult.EXTRA_GUID))
        assertTrue("synthetic editor must not request a running-service restart",
            !data.getBooleanExtra(ProfileEditorResult.EXTRA_RESTART_SERVICE, false))
    }

    private fun withSettings(activity: Class<out Activity>, block: () -> Unit) {
        launchAuditActivity<Activity>(Intent(context, activity)).use {
            try {
                compose.waitForIdle()
                block()
                compose.waitForIdle()
            } catch (failure: Throwable) {
                runCatching(::dumpNodes).onFailure { report("UI_DIAGNOSTICS unavailable=${it.javaClass.simpleName}") }
                throw failure
            }
        }
    }

    private fun row() = compose.onNode(hasText(title) and hasClickAction())
    private fun option(label: String) = compose.onNode(radio and hasText(label))

    private fun openChoices() {
        // The official scroll action uses Compose's layout/clipping and waits for recomposition.
        // Accessibility isVisibleToUser alone does not guarantee a safe row-center touch point.
        row().performScrollTo().assertIsDisplayed().performTouchInput { click() }
        compose.onAllNodes(radio).assertCountEquals(3)
    }

    private fun touchHevAfterOpening() {
        openChoices()
        touchHev()
    }

    private fun touchHev() {
        option(labels[1]).assertIsDisplayed().performTouchInput { click() }
        awaitSaved("hev")
    }

    private fun assertChoices(selected: String) {
        compose.onAllNodes(radio).assertCountEquals(3)
        for (label in labels) {
            val node = option(label).assertTextEquals(label).assertHasClickAction()
            if (label == selected) node.assertIsSelected() else node.assertIsNotSelected()
            val config = node.fetchSemanticsNode().config
            report("UI_BACKEND label=$label selected=${config[SemanticsProperties.Selected]} " +
                "click=${config.contains(SemanticsActions.OnClick)} focus=${config.contains(SemanticsActions.RequestFocus)}")
        }
    }

    private fun activateKey(key: Int, source: Int) {
        val navigation = if (source == InputDevice.SOURCE_DPAD) KeyEvent.KEYCODE_DPAD_DOWN else KeyEvent.KEYCODE_TAB
        injectKey(navigation, source)
        compose.waitForIdle()
        option(labels[2]).performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        injectKey(key, source)
    }

    private fun injectKey(key: Int, source: Int) {
        val now = SystemClock.uptimeMillis()
        for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
            assertTrue(automation.injectInputEvent(KeyEvent(now, now, action, key, 0, 0,
                KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, source), true))
        }
    }

    private fun awaitSaved(key: String) {
        compose.waitUntil(timeoutMillis = 8000) {
            MmkvManager.decodeSettingsString(AppConfig.PREF_TUN_BACKEND) == key &&
                compose.onAllNodes(radio).fetchSemanticsNodes(atLeastOneRootRequired = false).isEmpty()
        }
    }

    private fun dumpNodes() {
        val knownLabels = labels + title + listOf(R.string.title_settings, R.string.title_ui_settings,
            R.string.title_vpn_settings).map(context::getString)
        fun visit(node: AccessibilityNodeInfo, depth: Int) {
            val raw = listOfNotNull(node.text, node.contentDescription).joinToString(" ")
            val known = knownLabels.filter { raw.contains(it) }.joinToString("|")
            val bounds = Rect().also(node::getBoundsInScreen)
            // Never dump arbitrary settings values, editable text or credentials.
            report("UI_NODE depth=$depth class=${node.className} children=${node.childCount} known=$known " +
                "textLength=${raw.length} clickable=${node.isClickable} checkable=${node.isCheckable} " +
                "visible=${node.isVisibleToUser} focused=${node.isFocused} bounds=$bounds actions=${node.actionList.map { it.id }}")
            if (depth < 12) repeat(node.childCount) { node.getChild(it)?.let { child -> visit(child, depth + 1) } }
        }
        automation.rootInActiveWindow?.let { visit(it, 0) }
    }

    private fun report(message: String) = instrumentation.sendStatus(0, Bundle().apply { putString("stream", "$message\n") })
}
