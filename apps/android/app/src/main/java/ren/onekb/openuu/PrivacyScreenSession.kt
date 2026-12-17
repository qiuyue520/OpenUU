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
    private var confirmedBeforeIdentity: Boolean? = null

    fun reset() {
        timeout?.cancel()
        timeout = null
        target = null
        deviceId = null
        restoreChecked = false
        confirmedBeforeIdentity = null
        current.value = PrivacyScreenState()
    }

    fun identify(id: String) {
        // Only the authenticated session ID is suitable. Names and IPs can be reused.
        if (id.isBlank() || deviceId != null) return
        deviceId = id
        val remembered = confirmedBeforeIdentity?.also { save(id, it) } ?: load(id)
        confirmedBeforeIdentity = null
        current.value = current.value.copy(remembered = remembered)
        restoreIfReady()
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
            if (accepted) {
                val id = deviceId
                if (id == null) confirmedBeforeIdentity = requested
                else if (next.remembered != requested) {
                    save(id, requested)
                    next = next.copy(remembered = requested)
                }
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
