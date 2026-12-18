package ren.onekb.openuu

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** One startup per authenticated connection, independent of Activity rotation and periodic telemetry. */
internal class DesktopStartup(
    private val scope: CoroutineScope,
    private val privacy: StateFlow<PrivacyScreenState>,
    private val privacyWaitMs: Long = 1_800L,
    private val desktopWaitMs: Long = 10_000L
) {
    private val opening = MutableStateFlow(false)
    val loading = opening.asStateFlow()
    private var peer: CompletableDeferred<String>? = null
    private var job: Job? = null

    fun connected(enabled: Boolean, requestDesktop: () -> Unit) {
        cancel()
        if (!enabled) return
        opening.value = true
        val platform = CompletableDeferred<String>()
        peer = platform
        job = scope.launch {
            // The core announces the authenticated platform immediately after connected.
            // A Windows host need not advertise a desktop until we send StartSession.
            val os = withTimeoutOrNull(privacyWaitMs) { platform.await() }
            if (os == "android") {
                cancel()
                return@launch
            }
            if (os == "windows" && privacy.value.remembered) {
                withTimeoutOrNull(privacyWaitMs) {
                    privacy.first { state ->
                        val host = state.host
                        // A ready notification briefly precedes the automatic enable request.
                        host != null && !state.pending && (host.statusHint != "privacy.ready" ||
                            !host.supported || !host.allowedByHost || state.unconfirmed || !state.remembered)
                    }
                }
            }
            requestDesktop()
            // If a host never sends topology or video, let the user choose another target.
            delay(desktopWaitMs)
            cancel()
        }
    }

    fun identify(os: String) {
        peer?.complete(os)
        peer = null
    }

    fun cancel() {
        job?.cancel()
        job = null
        peer = null
        opening.value = false
    }
}
