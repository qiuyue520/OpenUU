package ren.onekb.openuu

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ren.onekb.openuu.ControlEvent.HostScreenPowerState

class PrivacyScreenSessionTest {
    private val saved = mutableSetOf<String>()
    private val sent = mutableListOf<Boolean>()
    private val ready = HostScreenPowerState(supported = true, allowedByHost = true, statusHint = "privacy.ready")
    private val active = ready.copy(screenOffActive = true, statusHint = "privacy.active")
    private val waiting = ready.copy(statusHint = "privacy.waiting")

    private fun CoroutineScope.session(canSend: Boolean = true, timeout: Long = 4_000L) = PrivacyScreenSession(
        scope = this,
        load = { it in saved },
        save = { id, enabled -> if (enabled) saved.add(id) else saved.remove(id) },
        send = { sent.add(it); canSend },
        timeoutMs = timeout
    )

    @Test fun choiceFollowsOnlyThatComputerAndSurvivesReconnect() = runBlocking {
        val initial = session()
        initial.identify("home")
        initial.receive(ready)
        initial.request(true)
        initial.request(true)
        assertTrue("home" in saved)
        assertFalse(initial.state.value.host!!.screenOffActive)
        initial.receive(active)
        assertEquals(setOf("home"), saved)

        val next = session()
        next.identify("office")
        next.receive(ready)
        assertEquals(listOf(true), sent)
        next.reset()
        next.receive(ready)
        next.identify("home")
        next.receive(ready)
        next.identify("home")
        assertEquals(listOf(true, true), sent)
        next.receive(active)
        next.request(false)
        assertTrue(saved.isEmpty())
        next.receive(ready)
        assertTrue(saved.isEmpty())
        next.reset()
        next.identify("home")
        next.receive(ready)
        assertEquals(listOf(true, true, false), sent)
    }

    @Test fun delayedIdentityDoesNotPreventManualControlOrApplyAnOldChoice() = runBlocking {
        val controller = session()
        controller.identify("")
        controller.receive(ready)
        controller.request(true)
        controller.receive(active)
        assertTrue(saved.isEmpty())
        controller.identify("home")
        controller.identify("other")
        assertEquals(setOf("home"), saved)
        assertEquals(listOf(true), sent)
        controller.reset()
        controller.receive(active)
        controller.request(false)
        controller.receive(ready)
        controller.identify("home")
        assertTrue(saved.isEmpty())
        assertEquals(listOf(true, false), sent)
    }

    @Test fun lockedRequestIsAcknowledgedWithoutClaimingCoverageAndCanBeCancelled() = runBlocking {
        val controller = session(timeout = 1)
        controller.identify("home")
        controller.receive(ready)
        controller.request(true)
        controller.receive(waiting)
        delay(10)
        val locked = controller.state.value
        assertFalse(locked.pending)
        assertFalse(locked.unconfirmed)
        assertTrue(locked.remembered)
        assertFalse(locked.host!!.screenOffActive)
        assertEquals("rail.privacy.waiting", privacyStatusKey(locked.host, false, true, false))
        controller.receive(active)
        controller.receive(waiting)
        controller.request(false)
        controller.receive(waiting)
        assertTrue(controller.state.value.pending)
        controller.receive(ready)
        assertTrue(saved.isEmpty())
        assertEquals(listOf(true, false), sent)
    }

    @Test fun onlyAuthorizedWindowsPrivacyEventsCanTriggerRestore() = runBlocking {
        saved.add("home")
        val controller = session()
        controller.identify("home")
        controller.receive(ready.copy(statusHint = "physical_screen_off"))
        assertNull(controller.state.value.host)
        for (denied in listOf(ready.copy(supported = false), ready.copy(allowedByHost = false))) {
            controller.reset()
            controller.identify("home")
            controller.receive(denied)
            controller.request(true)
            controller.receive(ready)
        }
        assertTrue(sent.isEmpty())
        assertTrue("home" in saved)
    }

    @Test fun localExitAndFailureDoNotRetryOrOverwriteTheUserChoice() = runBlocking {
        saved.add("home")
        val controller = session()
        controller.identify("home")
        controller.receive(ready)
        controller.receive(ready.copy(statusHint = "privacy.failed"))
        controller.receive(ready)
        assertFalse(controller.state.value.pending)
        assertEquals(listOf(true), sent)
        controller.request(true)
        controller.receive(active)
        controller.request(false)
        controller.receive(ready.copy(allowedByHost = false, statusHint = "privacy.local"))
        assertFalse(controller.state.value.pending)
        controller.receive(ready)
        assertTrue(saved.isEmpty())
        assertEquals(listOf(true, true, false), sent)
    }

    @Test fun timeoutPreservesChoiceWithoutClaimingCoverageOrCrossingSessions() = runBlocking {
        val controller = session(timeout = 1)
        controller.identify("home")
        controller.receive(ready)
        controller.request(true)
        withTimeout(1_000) { controller.state.first { it.unconfirmed } }
        assertFalse(controller.state.value.pending)
        controller.receive(active)
        assertTrue("home" in saved)
        controller.request(false)
        controller.reset()
        controller.identify("office")
        delay(10)
        assertEquals(PrivacyScreenState(identified = true), controller.state.value)
        val rejected = session(canSend = false)
        rejected.identify("office")
        rejected.receive(ready)
        rejected.request(true)
        assertTrue(rejected.state.value.unconfirmed)
        assertEquals(setOf("office"), saved)
        assertFalse(rejected.state.value.host!!.screenOffActive)
    }

    @Test fun checkboxDoesNotToggleCurrentCoverAndSurvivesImmediateDisconnect() = runBlocking {
        val c = session()
        c.identify("home")
        c.receive(ready)
        c.remember(true)
        assertTrue(sent.isEmpty())
        c.reset()
        c.identify("home")
        c.receive(ready)
        assertEquals(listOf(true), sent)
        c.remember(false)
        c.receive(active)
        assertTrue(c.state.value.host!!.screenOffActive)
        c.reset()
        c.identify("home")
        c.receive(ready)
        assertEquals(listOf(true), sent)
        assertTrue(saved.isEmpty())
    }
}
