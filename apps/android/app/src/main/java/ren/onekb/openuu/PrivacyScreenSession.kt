package ren.onekb.openuu

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import ren.onekb.openuu.ControlEvent.HostScreenPowerState

internal data class PrivacyScreenState(
    val host: HostScreenPowerState? = null,
    val identified: Boolean = false,
    val remembered: Boolean = false,
    val pending: Boolean = false,
    val unconfirmed: Boolean = false
)

/** All calls, including the acknowledgement timer, run on the main dispatcher. */
internal class PrivacyScreenSession(
    private val scope: CoroutineScope,
    private val load: (String) -> Boolean,
    private val save: (String, Boolean) -> Unit,
    private val send: (Boolean) -> Boolean,
    private val timeoutMs: Long = 4_000L
) {
    private val current = MutableStateFlow(PrivacyScreenState())
    val state = current.asStateFlow()
    private var deviceId: String? = null
    private var restoreChecked = false
    private var target: Boolean? = null
    private var timeout: Job? = null
    private var choiceBeforeIdentity: Boolean? = null

    fun reset() {
        timeout?.cancel()
        timeout = null
        target = null
        deviceId = null
        restoreChecked = false
        choiceBeforeIdentity = null
        current.value = PrivacyScreenState()
    }

    fun identify(id: String) {
        // Only the authenticated session ID is suitable. Names and IPs can be reused.
        if (id.isBlank() || deviceId != null) return
        deviceId = id
        val remembered = choiceBeforeIdentity?.also { save(id, it) } ?: load(id)
        choiceBeforeIdentity = null
        current.value = current.value.copy(identified = true, remembered = remembered)
        restoreIfReady()
    }

    // The user's choice survives a slow reply or immediate disconnect. Only
    // host reports can mark this session as actually covered.
    fun remember(enabled: Boolean) {
        val id = deviceId ?: return
        if (enabled == current.value.remembered) return
        save(id, enabled)
        current.value = current.value.copy(remembered = enabled)
    }

    fun receive(host: HostScreenPowerState) {
        // Android hosts also send this protocol message to control physical power.
        if (!host.statusHint.startsWith("privacy.")) return
        var next = current.value.copy(host = host, unconfirmed = false)
        val requested = target
        if (requested != null) {
            val rejected = !host.supported || !host.allowedByHost ||
                host.statusHint == "privacy.failed" || host.statusHint == "privacy.local"
            // Windows accepts a request while locked, then installs the cover on unlock.
            // A repeated waiting report must never acknowledge a cancellation.
            val accepted = !rejected && if (requested) {
                host.screenOffActive || host.statusHint == "privacy.waiting"
            } else {
                !host.screenOffActive && host.statusHint == "privacy.ready"
            }
            if (accepted || rejected) {
                timeout?.cancel()
                timeout = null
                target = null
                next = next.copy(pending = false)
            }
        }
        current.value = next
        restoreIfReady()
    }

    private fun restoreIfReady() {
        val host = current.value.host ?: return
        if (restoreChecked || deviceId == null) return
        // Never re-arm after a local emergency exit, a denial or a failed attempt.
        restoreChecked = true
        if (current.value.remembered && host.statusHint == "privacy.ready" && !host.screenOffActive) {
            request(true)
        }
    }

    fun request(enabled: Boolean) {
        val host = current.value.host ?: return
        if (target != null || !host.supported || !host.allowedByHost ||
            host.statusHint == "privacy.local" ||
            enabled == (host.screenOffActive || host.statusHint == "privacy.waiting")
        ) return
        restoreChecked = true
        if (deviceId == null) choiceBeforeIdentity = enabled else remember(enabled)
        target = enabled
        current.value = current.value.copy(pending = true, unconfirmed = false)
        if (!send(enabled)) {
            failRequest()
        } else if (target != null) {
            timeout = scope.launch {
                delay(timeoutMs)
                failRequest()
            }
        }
    }

    private fun failRequest() {
        timeout = null
        target = null
        current.value = current.value.copy(pending = false, unconfirmed = true)
    }
}
