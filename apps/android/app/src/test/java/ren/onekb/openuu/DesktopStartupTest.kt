package ren.onekb.openuu

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import ren.onekb.openuu.ControlEvent.HostScreenPowerState

class DesktopStartupTest {
    private val privacy = MutableStateFlow(PrivacyScreenState())

    @Test fun startsWithoutTopologyAndIgnoresRepeatedPlatformReports() = runBlocking {
        val startup = DesktopStartup(this, privacy)
        var count = 0
        startup.connected(true) { count++ }
        assertTrue(startup.loading.value)
        startup.identify("windows")
        startup.identify("windows")
        yield()
        startup.identify("windows")
        yield()
        assertEquals(1, count)
        startup.cancel()
        assertFalse(startup.loading.value)
    }

    @Test fun rememberedPrivacyWaitsForTheHostBeforeStarting() = runBlocking {
        val ready = HostScreenPowerState(supported = true, allowedByHost = true, statusHint = "privacy.ready")
        privacy.value = PrivacyScreenState(remembered = true)
        val startup = DesktopStartup(this, privacy)
        val opened = CompletableDeferred<Unit>()
        startup.connected(true) { opened.complete(Unit) }
        startup.identify("windows")
        yield()
        privacy.value = privacy.value.copy(host = ready, pending = true)
        yield()
        assertFalse(opened.isCompleted)
        privacy.value = privacy.value.copy(
            host = ready.copy(statusHint = "privacy.active", screenOffActive = true), pending = false
        )
        withTimeout(1000) { opened.await() }
        startup.cancel()
    }

    @Test fun cancelReconnectAndAndroidDoNotLaunchStaleRequests() = runBlocking {
        val startup = DesktopStartup(this, privacy)
        startup.connected(true) { error("cancelled") }
        startup.identify("windows")
        startup.cancel()
        startup.connected(false) { error("disabled") }
        assertFalse(startup.loading.value)
        startup.connected(true) { error("previous connection") }
        startup.connected(true) { error("Android host") }
        startup.identify("android")
        withTimeout(1000) { startup.loading.first { !it } }
        Unit
    }

    @Test fun missingPlatformOrPrivacyReportCannotBlockTheLauncherForever() = runBlocking {
        val startup = DesktopStartup(this, privacy, privacyWaitMs = 10, desktopWaitMs = 10)
        var count = 0
        privacy.value = PrivacyScreenState(remembered = true)
        for (os in listOf(null, "windows")) {
            startup.connected(true) { count++ }
            if (os != null) startup.identify(os)
            withTimeout(1000) { startup.loading.first { !it } }
        }
        assertEquals(2, count)
    }
}
