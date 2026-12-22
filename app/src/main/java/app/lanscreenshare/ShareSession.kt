package app.lanscreenshare

import android.content.Context
import android.content.Intent
import android.util.Log
import app.lanscreenshare.net.Asset
import app.lanscreenshare.net.LanServer
import app.lanscreenshare.signal.Viewer
import app.lanscreenshare.signal.ViewerHub
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * One sharing session, from consent to stop. Owns a single worker thread on which everything
 * except socket I/O happens. Methods may be called from any thread and do not block.
 */
class ShareSession(
    private val context: Context,
    private val callbacks: Callbacks,
) {
    /** Called on arbitrary threads. */
    interface Callbacks {
        fun onUrl(url: String)
        fun onViewers(viewers: List<Viewer>)
        /** The session cannot continue; [error] is null if the system or user ended it. */
        fun onEnded(error: String?)
    }

    val code: String = ViewerHub.newCode()

    // Work that arrives after stop() is dropped instead of throwing at the caller.
    private val worker = object : ScheduledThreadPoolExecutor(
        1, { Thread(it, "share-session") }, DiscardPolicy()
    ) {
        // The executor would otherwise swallow exceptions without a trace.
        override fun afterExecute(task: Runnable, error: Throwable?) {
            super.afterExecute(task, error)
            if (task !is Future<*> || !task.isDone || task.isCancelled) return
            try {
                task.get()
            } catch (e: ExecutionException) {
                Log.e(TAG, "session task failed", e.cause)
            }
        }
    }.apply { executeExistingDelayedTasksAfterShutdownPolicy = false }

    private val streamer = ScreenStreamer(context, worker, StreamEvents())
    private val hub = ViewerHub(code, HubEvents(), worker)
    private val assets: Map<String, Asset> by lazy(::loadAssets)

    // Worker thread only.
    private var server: LanServer? = null

    /** Read by the hub's callbacks, which may run on socket threads. */
    @Volatile
    private var address: String? = null

    fun start(consent: Intent, size: CaptureSize) = worker.execute {
        try {
            streamer.start(consent, size)
        } catch (e: RuntimeException) {
            Log.e(TAG, "capture failed", e)
            callbacks.onEnded("Android refused to start screen capture.")
            return@execute
        }
        // Polling rather than NetworkCallback: hotspot changes are not reported to callbacks.
        worker.scheduleWithFixedDelay(::followNetwork, 0, NETWORK_POLL_SECONDS, TimeUnit.SECONDS)
        worker.scheduleWithFixedDelay(streamer::repeatFrame, 1, 1, TimeUnit.SECONDS)
    }

    fun approve(id: String) = worker.execute { hub.approve(id) }
    fun deny(id: String) = worker.execute { hub.deny(id) }
    fun disconnect(id: String) = worker.execute { hub.disconnect(id, "removed") }
    fun resize(size: CaptureSize) = worker.execute { streamer.resize(size) }

    fun stop() = worker.execute {
        try {
            hub.closeAll("stopped")
            server?.stop()
            server = null
            streamer.release()
        } finally {
            // Must happen in here: shutting down from outside would discard this very task,
            // because a scheduled executor counts everything still queued as "delayed".
            worker.shutdown()
        }
    }

    /** Moves the server when the phone changes network. Screen capture carries on meanwhile. */
    private fun followNetwork() {
        val current = LanAddress.find(context)
        if (current?.hostAddress == address && (current == null || server != null)) return

        hub.closeAll("network_changed")
        server?.stop()
        server = null
        address = null
        if (current == null) return callbacks.onUrl("")

        val bind = mutableListOf<InetAddress>(current)
        // Lets CI reach the server through `adb forward`. Never part of a release build.
        if (BuildConfig.DEBUG) bind += InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

        for (port in PORTS) {
            val candidate = LanServer(bind, port, assets, hub)
            try {
                candidate.start()
            } catch (e: IOException) {
                Log.w(TAG, "port $port unavailable: ${e.message}")
                continue
            }
            server = candidate
            address = current.hostAddress
            // The code sits in the fragment, which browsers never send over the network.
            return callbacks.onUrl("http://${current.hostAddress}:$port/#$code")
        }
        callbacks.onUrl("") // retried on the next poll
    }

    private fun loadAssets(): Map<String, Asset> {
        fun asset(name: String, type: String) =
            Asset("$type; charset=utf-8", context.assets.open("viewer/$name").use { it.readBytes() })
        return mapOf(
            "/" to asset("index.html", "text/html"),
            "/viewer.css" to asset("viewer.css", "text/css"),
            "/viewer.js" to asset("viewer.js", "text/javascript"),
        )
    }

    private inner class HubEvents : ViewerHub.Listener {
        override fun onViewersChanged(viewers: List<Viewer>) = callbacks.onViewers(viewers)
        override fun onApproved(id: String) = worker.execute {
            address?.let { streamer.addViewer(id, it) }
        }
        override fun onLeft(id: String) = worker.execute { streamer.removeViewer(id) }
        override fun onAnswer(id: String, sdp: String) = worker.execute { streamer.setAnswer(id, sdp) }
        override fun onCandidate(id: String, candidate: ViewerHub.Candidate) =
            worker.execute { streamer.addCandidate(id, candidate) }
    }

    private inner class StreamEvents : ScreenStreamer.Events {
        override fun onOffer(id: String, sdp: String) = hub.sendOffer(id, sdp)
        override fun onLocalCandidate(id: String, candidate: ViewerHub.Candidate) =
            hub.sendCandidate(id, candidate)
        override fun onViewerFailed(id: String) = worker.execute { hub.disconnect(id, "media_failed") }
        override fun onProjectionStopped() = callbacks.onEnded(null)
        override fun onContentResized(width: Int, height: Int) = resize(CaptureSize.fit(width, height))
    }

    private companion object {
        const val TAG = "ShareSession"
        const val NETWORK_POLL_SECONDS = 3L
        val PORTS = 8080..8089
    }
}
