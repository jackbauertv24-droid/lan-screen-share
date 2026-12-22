package app.lanscreenshare

import app.lanscreenshare.signal.Viewer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class ShareUi(
    val phase: Phase = Phase.IDLE,
    val code: String = "",
    /** Empty while there is no usable network. */
    val url: String = "",
    val viewers: List<Viewer> = emptyList(),
    /** Why the last session ended, if it did not simply get stopped. */
    val error: String? = null,
) {
    enum class Phase { IDLE, STARTING, SHARING }
}

/** Written only by [ShareService] on the main thread; the UI collects it. */
object ShareState {
    private val mutable = MutableStateFlow(ShareUi())
    val ui: StateFlow<ShareUi> = mutable.asStateFlow()

    internal fun set(value: ShareUi) {
        mutable.value = value
    }
}
