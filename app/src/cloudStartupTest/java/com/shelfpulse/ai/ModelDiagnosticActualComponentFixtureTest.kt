package com.shelfpulse.ai

import android.app.LocaleManager
import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.util.Log
import android.view.View
import androidx.activity.compose.setContent
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.unit.LayoutDirection
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.shelfpulse.ai.nativebridge.ModelStartupResult
import com.shelfpulse.ai.ui.MainActivity
import com.shelfpulse.ai.ui.screens.ModelDiagnosticScreen
import com.shelfpulse.ai.ui.theme.ShelfPulseShellTheme
import com.shelfpulse.ai.ui.theme.ShelfPulseThemeStorage
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Actual production diagnostic component hosted by a disposable model-free Activity.
 * State is supplied by this fixture, not a claim about weighted startup or native inference.
 */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class ModelDiagnosticActualComponentFixtureTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun persistentDiagnosticHasNoRetryAndTransientRetryIsTouchable() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val app = inst.targetContext.applicationContext as ShelfPulseApplication
        check(BuildConfig.MODEL_FREE && app.packageName == "com.shelfpulse.ai.emulator")
        check(Build.VERSION.SDK_INT == 35 && Build.SUPPORTED_ABIS.first() == "x86_64")
        val language = requireNotNull(InstrumentationRegistry.getArguments().getString("fixtureLocale"))
        check(language in listOf("en", "ar"))
        val ar = language == "ar"
        val localeManager = requireNotNull(app.getSystemService(LocaleManager::class.java))
        check(localeManager.applicationLocales.get(0)?.language == language)
        val network = requireNotNull(app.getSystemService(android.net.ConnectivityManager::class.java))
        fun offline(): Boolean = network.activeNetwork == null
        fun modelIdle(): Boolean = !app.nativeEngine.modelReady.value && app.nativeEngine.detectorEpoch() == null
        check(offline() && modelIdle())
        val callbackCount = AtomicInteger()
        val direction = AtomicReference<LayoutDirection>()
        val densityScale = AtomicReference<Float>()
        val suppliedResult = mutableStateOf(ModelStartupResult.REPAIR_SLOTS_EXHAUSTED)
        var activity: MainActivity? = null
        fun activeHost(): MainActivity? {
            var result: MainActivity? = null
            inst.runOnMainSync {
                val resumed = ActivityLifecycleMonitorRegistry.getInstance()
                    .getActivitiesInStage(Stage.RESUMED).filterIsInstance<MainActivity>()
                val candidate = resumed.singleOrNull()
                if (candidate != null && !candidate.isDestroyed && !candidate.isFinishing &&
                    candidate.lifecycle.currentState == Lifecycle.State.RESUMED &&
                    candidate.resources.configuration.locales.get(0)?.language == language &&
                    candidate.resources.configuration.layoutDirection ==
                        (if (ar) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR)) result = candidate
            }
            return result
        }
        fun exactText(label: String) = hasText(label, substring = false, ignoreCase = false)
        fun displayText(label: String) {
            // The real component has a vertical scroll parent; this is a test
            // scroll through its actual semantics, not a fabricated label.
            compose.onNode(exactText(label)).performScrollTo().assertIsDisplayed()
        }
        try {
            inst.waitForIdleSync()
            activity = inst.startActivitySync(Intent(app, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
            var ready: MainActivity? = null
            val end = android.os.SystemClock.uptimeMillis() + 15_000
            while (android.os.SystemClock.uptimeMillis() < end && ready == null) {
                ready = activeHost()
                if (ready == null) android.os.SystemClock.sleep(100)
            }
            val host = requireNotNull(ready) { "Component host locale/resume unavailable" }
            activity = host
            val configuration: Configuration = host.resources.configuration
            if (ar) check(configuration.fontScale >= 1.3f) { "Arabic large-text fixture requires font scale >= 1.3" }
            val title = host.getString(R.string.model_repair_slots_title)
            val message = host.getString(R.string.model_repair_slots_msg)
            val transientTitle = host.getString(R.string.model_missing_title)
            val transientMessage = host.getString(R.string.model_missing_msg)
            val retryLabel = host.getString(R.string.model_retry)
            check(title != transientTitle && message != transientMessage)
            // Locale-specific safety instruction, exact product string checked
            // below. This also guards against an accidental reinstall message.
            check(message.contains(if (ar) "لا تحذف التطبيق أو تمسح بياناته" else "Do not uninstall or clear app data"))
            check(transientMessage.contains(if (ar) "لا تحذف التطبيق أو تمسح بياناته" else "Do not uninstall or clear app data"))

            inst.runOnMainSync {
                val themeMode = ShelfPulseThemeStorage(app).read()
                host.setContent {
                    ShelfPulseShellTheme(themeMode) {
                        val actualDirection = LocalLayoutDirection.current
                        val actualScale = LocalDensity.current.fontScale
                        SideEffect {
                            direction.set(actualDirection)
                            densityScale.set(actualScale)
                        }
                        ModelDiagnosticScreen(result = suppliedResult.value, onRetry = {
                            // Component-local test callback only. No startup,
                            // file management, model activation or native call.
                            callbackCount.incrementAndGet()
                        })
                    }
                }
            }
            compose.waitForIdle()
            check(direction.get() == if (ar) LayoutDirection.Rtl else LayoutDirection.Ltr)
            if (ar) check(densityScale.get() >= 1.3f)
            displayText(title)
            displayText(message)
            val scrollNodes = compose.onAllNodes(hasScrollAction()).fetchSemanticsNodes()
            val scrollRangePositive = scrollNodes.any {
                it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange)?.maxValue()?.let { max -> max > 0f } == true
            }
            val retryLabelMatcher = exactText(retryLabel) or hasContentDescription(retryLabel)
            compose.onAllNodes(retryLabelMatcher, useUnmergedTree = true).assertCountEquals(0)
            compose.onAllNodes(hasClickAction()).assertCountEquals(0)
            check(callbackCount.get() == 0 && activeHost() === host && modelIdle() && offline())
            Log.i("ShelfPulseDiagnosticQA", "MODEL_DIAGNOSTIC_PERSISTENT_NO_RETRY " + language)
            Log.i("ShelfPulseDiagnosticDiag", "PERSISTENT_LOCALE " + language + " rtl=" +
                (direction.get() == LayoutDirection.Rtl) + " fontScale=" + densityScale.get() +
                " scrollRangePositive=" + scrollRangePositive + " retryCount=" + callbackCount.get())

            inst.runOnMainSync { suppliedResult.value = ModelStartupResult.ASSETS_UNAVAILABLE }
            compose.waitForIdle()
            displayText(transientTitle)
            displayText(transientMessage)
            compose.onAllNodes(exactText(title), useUnmergedTree = true).assertCountEquals(0)
            val enabledRetry = exactText(retryLabel) and hasClickAction() and isEnabled()
            compose.onAllNodes(enabledRetry).assertCountEquals(1)
            val retry = compose.onNode(enabledRetry).performScrollTo().assertIsDisplayed().assertIsEnabled()
            val bounds = retry.fetchSemanticsNode().boundsInRoot
            check(bounds.width > 0f && bounds.height > 0f && callbackCount.get() == 0)
            // Exactly one real physical Compose touch on the enabled control.
            retry.performTouchInput { click() }
            compose.waitForIdle()
            check(callbackCount.get() == 1 && activeHost() === host && modelIdle() && offline())
            Log.i("ShelfPulseDiagnosticQA", "MODEL_DIAGNOSTIC_TRANSIENT_RETRY_TOUCH_ONCE " + language)
        } catch (failure: Throwable) {
            Log.i("ShelfPulseDiagnosticDiag", "COMPONENT_FAILURE " + language +
                " type=" + failure.javaClass.simpleName + " offline=" + offline() +
                " modelIdle=" + modelIdle() + " retryCount=" + callbackCount.get())
            throw failure
        } finally {
            inst.runOnMainSync { activity?.finish() }
        }
    }
}
