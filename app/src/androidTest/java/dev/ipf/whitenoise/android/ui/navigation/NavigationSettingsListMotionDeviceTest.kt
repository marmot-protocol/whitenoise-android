@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.navigation

import android.os.SystemClock
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import dev.ipf.whitenoise.android.BackOptInFixtureActivity
import dev.ipf.whitenoise.android.ManualDeviceFixture
import dev.ipf.whitenoise.android.ui.chats.ChatListUnreadPullSurface
import dev.ipf.whitenoise.android.ui.common.LocalSearchCollapse
import dev.ipf.whitenoise.android.ui.common.animatePublicKeyExpansion
import dev.ipf.whitenoise.android.ui.common.rememberSearchCollapse
import dev.ipf.whitenoise.android.ui.common.searchCollapseHost
import dev.ipf.whitenoise.android.ui.common.searchExpandReveal
import dev.ipf.whitenoise.android.ui.settings.rememberRouteMotionModifier
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Clockless real-device verification of Wave 5 navigation, Settings morph, search expand/collapse,
 * unread pull surface, and public-key expansion on AMOLED.
 */
@ManualDeviceFixture
@RunWith(AndroidJUnit4::class)
class NavigationSettingsListMotionDeviceTest {
    @get:Rule
    val scenario = ActivityScenarioRule(BackOptInFixtureActivity::class.java)

    /** Exercises search reveal, unread pull, public key expand, and Settings bubble morph close. */
    @Test
    fun navigationSettingsSearchAndUnreadPullAnimateSmoothlyOnDevice() {
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        mountShowcase()
        val searchBtn = checkNotNull(device.wait(Until.findObject(By.text("Toggle search")), TIMEOUT_MS))
        SystemClock.sleep(HOLD_MS)

        searchBtn.click()
        SystemClock.sleep(HOLD_MS)
        searchBtn.click()
        SystemClock.sleep(HOLD_MS)

        val keyBtn = checkNotNull(device.wait(Until.findObject(By.text("Expand key")), TIMEOUT_MS))
        keyBtn.click()
        SystemClock.sleep(HOLD_MS)
        keyBtn.click()
        SystemClock.sleep(HOLD_MS)

        val row = checkNotNull(device.wait(Until.findObject(By.text("Design review")), TIMEOUT_MS))
        val cx = row.visibleBounds.centerX()
        val startY = row.visibleBounds.centerY()
        device.swipe(cx, startY, cx, startY + PULL_PX, SWIPE_STEPS)
        SystemClock.sleep(HOLD_MS)
        device.swipe(cx, startY, cx, startY + PULL_PX, SWIPE_STEPS)
        SystemClock.sleep(HOLD_MS)

        val settingsBtn = checkNotNull(device.wait(Until.findObject(By.text("Open Settings")), TIMEOUT_MS))
        settingsBtn.click()
        val backBtn = checkNotNull(device.wait(Until.findObject(By.text("Back to Chats")), TIMEOUT_MS))
        SystemClock.sleep(HOLD_MS)
        backBtn.click()
        assertNotNull(device.wait(Until.findObject(By.text("Open Settings")), TIMEOUT_MS))
        SystemClock.sleep(HOLD_MS)
    }

    @OptIn(ExperimentalComposeUiApi::class)
    private fun mountShowcase() {
        scenario.scenario.onActivity { activity ->
            activity.enableEdgeToEdge()
            activity.setContent {
                WhiteNoiseTheme(darkTheme = true, amoled = true) {
                    Surface(
                        modifier = Modifier.fillMaxSize().semantics { testTagsAsResourceId = true },
                        color = MaterialTheme.colorScheme.background,
                    ) {
                        NavigationSettingsShowcaseContent()
                    }
                }
            }
        }
    }

    private companion object {
        const val TIMEOUT_MS = 5_000L
        const val HOLD_MS = 650L
        const val PULL_PX = 420
        const val SWIPE_STEPS = 24
    }
}

@Composable
private fun NavigationSettingsShowcaseContent() {
    var depth by remember { mutableIntStateOf(0) }
    var searchOpen by remember { mutableStateOf(false) }
    var unreadOnly by remember { mutableStateOf(false) }
    var keyExpanded by remember { mutableStateOf(false) }
    val routeMotion =
        rememberRouteMotionModifier(
            target = depth,
            depth = depth,
            ownerKey = Unit,
            animationsEnabled = true,
            topLevelBubble = true,
        )
    Box(Modifier.fillMaxSize().then(routeMotion).background(MaterialTheme.colorScheme.background)) {
        if (depth == 0) {
            ChatsHomeShowcase(
                searchOpen = searchOpen,
                unreadOnly = unreadOnly,
                keyExpanded = keyExpanded,
                onToggleSearch = { searchOpen = !searchOpen },
                onUnreadChange = { unreadOnly = it },
                onToggleKey = { keyExpanded = !keyExpanded },
                onOpenSettings = { depth = 1 },
            )
        } else {
            SettingsDetailShowcase(onBack = { depth = 0 })
        }
    }
}

@Composable
@Suppress("LongParameterList")
private fun ChatsHomeShowcase(
    searchOpen: Boolean,
    unreadOnly: Boolean,
    keyExpanded: Boolean,
    onToggleSearch: () -> Unit,
    onUnreadChange: (Boolean) -> Unit,
    onToggleKey: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val collapse = rememberSearchCollapse(searchOpen, animationsEnabled = true)
    Column(
        modifier = Modifier.fillMaxSize().statusBarsPadding().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Navigation, Settings & Lists", style = MaterialTheme.typography.headlineSmall)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = onToggleSearch) { Text("Toggle search") }
            OutlinedButton(onClick = onToggleKey) { Text("Expand key") }
            OutlinedButton(onClick = onOpenSettings) { Text("Open Settings") }
        }
        Surface(Modifier.fillMaxWidth().searchCollapseHost(collapse), shape = RoundedCornerShape(16.dp)) {
            CompositionLocalProvider(LocalSearchCollapse provides collapse) {
                Box(Modifier.padding(8.dp)) {
                    if (searchOpen) {
                        OutlinedTextField(
                            value = "animation polish",
                            onValueChange = {},
                            modifier = Modifier.fillMaxWidth().searchExpandReveal(animationsEnabled = true),
                        )
                    } else {
                        Spacer(Modifier.fillMaxWidth().height(56.dp))
                    }
                }
            }
        }
        Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
            Text(
                text =
                    if (keyExpanded) {
                        "npub1demokey00000000000000000000000000000000000000000000000000"
                    } else {
                        "npub1demokey...0000"
                    },
                modifier = Modifier.fillMaxWidth().padding(14.dp).animatePublicKeyExpansion(keyExpanded),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            ChatsUnreadPullList(unreadOnly = unreadOnly, onUnreadChange = onUnreadChange)
        }
    }
}

@Composable
private fun ChatsUnreadPullList(
    unreadOnly: Boolean,
    onUnreadChange: (Boolean) -> Unit,
) {
    ChatListUnreadPullSurface(
        unreadOnly = unreadOnly,
        actionsAvailable = true,
        gestureEnabled = true,
        atTop = { true },
        onUnreadOnlyChange = onUnreadChange,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxSize()) {
            listOf("Design review", "Release QA", "Relay status").forEach { title ->
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        title,
                        modifier = Modifier.padding(18.dp),
                        style = MaterialTheme.typography.titleMedium,
                    )
                }
            }
        }
    }
}

@Composable
private fun SettingsDetailShowcase(onBack: () -> Unit) {
    Column(
        modifier =
            Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.surfaceContainerLow)
                .statusBarsPadding()
                .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text("Settings", style = MaterialTheme.typography.headlineMedium)
        Surface(shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
            Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Appearance & Motion", style = MaterialTheme.typography.titleMedium)
                Text("AMOLED surface morph preserves continuous bounds on open and Back.")
            }
        }
        Button(onClick = onBack) { Text("Back to Chats") }
    }
}
