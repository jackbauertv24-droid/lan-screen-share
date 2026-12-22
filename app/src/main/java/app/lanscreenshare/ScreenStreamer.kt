package app.lanscreenshare

import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjection
import android.util.Log
import app.lanscreenshare.signal.ViewerHub.Candidate
import org.webrtc.CapturerObserver
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.ScreenCapturerAndroid
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoFrame
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import java.util.concurrent.Executor

/**
 * Captures the screen once and sends it to each approved viewer over its own PeerConnection.
 *
 * Not thread-safe by design: every public method must be called on [executor], a single
 * thread. WebRTC callbacks arrive on other threads and only ever post back to it, so nothing
 * can touch a native object that has already been disposed.
 */
class ScreenStreamer(
    private val context: Context,
    private val executor: Executor,
    private val events: Events,
) {
    /** Called on arbitrary threads. */
    interface Events {
        fun onOffer(id: String, sdp: String)
        fun onLocalCandidate(id: String, candidate: Candidate)
        fun onViewerFailed(id: String)
        fun onProjectionStopped()
        /** Android 14+: the shared app or display changed size. */
        fun onContentResized(width: Int, height: Int)
    }

    private class Peer(val connection: PeerConnection) {
        var remoteSet = false
        val waiting = mutableListOf<IceCandidate>()
    }

    private val peers = HashMap<String, Peer>()
    private var released = false
    private var size = CaptureSize(2, 2)

    private var egl: EglBase? = null
    private var factory: PeerConnectionFactory? = null
    private var source: VideoSource? = null
    private var track: VideoTrack? = null
    private var textures: SurfaceTextureHelper? = null
    private var capturer: ScreenCapturerAndroid? = null

    fun start(consent: Intent, initialSize: CaptureSize) {
        size = initialSize
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(context).createInitializationOptions()
        )
        val egl = EglBase.create().also { this.egl = it }
        val factory = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, true, true))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
            .createPeerConnectionFactory().also { this.factory = it }
        val source = factory.createVideoSource(/* isScreencast = */ true).also { this.source = it }
        track = factory.createVideoTrack("screen", source)
        val textures = SurfaceTextureHelper.create("screen-capture", egl.eglBaseContext)
            .also { this.textures = it }

        val capturer = ScreenCapturerAndroid(consent, object : MediaProjection.Callback() {
            override fun onStop() = events.onProjectionStopped()
            override fun onCapturedContentResize(width: Int, height: Int) =
                events.onContentResized(width, height)
        }).also { this.capturer = it }
        capturer.initialize(textures, context, RestampingObserver(source.capturerObserver))
        capturer.startCapture(size.width, size.height, FRAME_RATE)
    }

    fun resize(newSize: CaptureSize) {
        if (released || newSize == size) return
        size = newSize
        capturer?.changeCaptureFormat(size.width, size.height, FRAME_RATE)
    }

    /**
     * Sends the latest picture again. Android only delivers frames when the screen changes, so
     * on a static screen a new viewer would otherwise get no picture. Called regularly while
     * someone watches, because a single frame can be lost while the connection starts up.
     */
    fun repeatFrame() {
        if (released || peers.isEmpty()) return
        // Before the first real frame there is only an empty texture to send.
        if ((capturer?.numCapturedFrames ?: 0) > 0) textures?.forceFrame()
    }

    /** @param lanAddress the only local address offered, so mobile or VPN addresses never leak. */
    fun addViewer(id: String, lanAddress: String) {
        val factory = factory ?: return
        val track = track ?: return
        if (released || id in peers) return

        val config = PeerConnection.RTCConfiguration(emptyList()).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
            tcpCandidatePolicy = PeerConnection.TcpCandidatePolicy.DISABLED
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
        }
        val connection = factory.createPeerConnection(config, PeerObserver(id, lanAddress))
            ?: return events.onViewerFailed(id)
        peers[id] = Peer(connection)
        connection.addTrack(track, listOf("screen"))
        connection.createOffer(object : SimpleSdpObserver(id, "create offer") {
            override fun onCreateSuccess(sdp: SessionDescription) = onPeer(id) {
                // Sent first: setLocalDescription starts producing candidates, which must follow it.
                events.onOffer(id, sdp.description)
                it.connection.setLocalDescription(SimpleSdpObserver(id, "set offer"), sdp)
            }
        }, MediaConstraints())
    }

    fun setAnswer(id: String, sdp: String) {
        val peer = peers[id] ?: return
        peer.connection.setRemoteDescription(object : SimpleSdpObserver(id, "set answer") {
            override fun onSetSuccess() = onPeer(id) {
                it.remoteSet = true
                it.waiting.forEach(it.connection::addIceCandidate)
                it.waiting.clear()
            }
        }, SessionDescription(SessionDescription.Type.ANSWER, sdp))
    }

    fun addCandidate(id: String, candidate: Candidate) {
        val peer = peers[id] ?: return
        val ice = IceCandidate(candidate.mid.orEmpty(), candidate.index, candidate.sdp)
        if (peer.remoteSet) peer.connection.addIceCandidate(ice) else peer.waiting += ice
    }

    fun removeViewer(id: String) {
        // dispose() closes the connection and frees its native memory; close() alone leaks it.
        peers.remove(id)?.connection?.dispose()
    }

    fun release() {
        if (released) return
        released = true
        peers.keys.toList().forEach(::removeViewer)
        capturer?.let {
            quietly { it.stopCapture() }
            quietly { it.dispose() }
        }
        quietly { track?.dispose() }
        quietly { source?.dispose() }
        quietly { textures?.dispose() }
        quietly { factory?.dispose() }
        quietly { egl?.release() }
        capturer = null
        track = null
        source = null
        textures = null
        factory = null
        egl = null
    }

    private fun quietly(action: () -> Unit) = try {
        action()
    } catch (e: RuntimeException) {
        Log.w(TAG, "cleanup step failed", e)
        Unit
    }

    private fun onPeer(id: String, action: (Peer) -> Unit) = executor.execute { peers[id]?.let(action) }

    /** A repeated frame keeps its old capture time, which would upset the receiver's timing. */
    private class RestampingObserver(private val target: CapturerObserver) : CapturerObserver {
        override fun onCapturerStarted(success: Boolean) = target.onCapturerStarted(success)
        override fun onCapturerStopped() = target.onCapturerStopped()
        // Shares the buffer without retaining it: the caller still releases the original frame.
        override fun onFrameCaptured(frame: VideoFrame) =
            target.onFrameCaptured(VideoFrame(frame.buffer, frame.rotation, System.nanoTime()))
    }

    private open inner class SimpleSdpObserver(
        private val id: String,
        private val step: String,
    ) : SdpObserver {
        override fun onCreateSuccess(sdp: SessionDescription) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(error: String?) = failed(error)
        override fun onSetFailure(error: String?) = failed(error)

        private fun failed(error: String?) {
            Log.w(TAG, "could not $step: $error")
            events.onViewerFailed(id)
        }
    }

    private inner class PeerObserver(
        private val id: String,
        private val lanAddress: String,
    ) : PeerConnection.Observer {
        override fun onIceCandidate(candidate: IceCandidate) {
            // "candidate:<foundation> <component> <protocol> <priority> <address> <port> ..."
            if (candidate.sdp.split(' ').getOrNull(4) != lanAddress) return
            events.onLocalCandidate(id, Candidate(candidate.sdpMid, candidate.sdpMLineIndex, candidate.sdp))
        }

        override fun onConnectionChange(state: PeerConnection.PeerConnectionState) {
            Log.i(TAG, "viewer connection: $state")
            when (state) {
                PeerConnection.PeerConnectionState.CONNECTED -> onPeer(id) { repeatFrame() }
                PeerConnection.PeerConnectionState.FAILED -> events.onViewerFailed(id)
                else -> Unit
            }
        }

        override fun onSignalingChange(state: PeerConnection.SignalingState?) {}
        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {}
        override fun onIceConnectionReceivingChange(receiving: Boolean) {}
        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {}
        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}
        override fun onAddStream(stream: MediaStream?) {}
        override fun onRemoveStream(stream: MediaStream?) {}
        override fun onDataChannel(channel: DataChannel?) {}
        override fun onRenegotiationNeeded() {}
        override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) {}
    }

    private companion object {
        const val TAG = "ScreenStreamer"
        const val FRAME_RATE = 30
    }
}
