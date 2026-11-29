package com.intj.layover.calling

/**
 * Pure, deterministic coordinator for WebRTC video renderer lifecycle and [org.webrtc.VideoTrack]
 * sink attachment.
 *
 * Guarantees:
 * 1. A video track sink is attached (`addSink`) ONLY after the renderer has been initialized against
 *    the current `EglBase.Context` AND the host view is attached, visible, laid out, and backed by
 *    a valid Surface.
 * 2. The video track is explicitly enabled (`setEnabled(true)`) whenever attached.
 * 3. Changing tracks, losing the Surface on backgrounding (`ON_STOP`), re-initializing against a
 *    new `EglBase.Context` on foreground return, or disposing cleanly removes the previous sink
 *    without leaking or double-releasing the renderer.
 */
class VideoSurfaceBindingCoordinator<Track : Any, Renderer : Any>(
    private val onInitRenderer: (Renderer, Any) -> Boolean,
    private val onReleaseRenderer: (Renderer) -> Unit,
    private val onEnableTrack: (Track) -> Unit,
    private val onAddSink: (Track, Renderer) -> Unit,
    private val onRemoveSink: (Track, Renderer) -> Unit
) {
    private var renderer: Renderer? = null
    private var eglContextTag: Any? = null
    private var desiredTrack: Track? = null
    private var attachedTrack: Track? = null

    var isInitialized: Boolean = false
        private set

    var isViewReady: Boolean = false
        private set

    var isReleased: Boolean = false
        private set

    val currentAttachedTrack: Track?
        get() = attachedTrack

    /**
     * Binds and initializes [newRenderer] against [eglContext]. If a different renderer was
     * previously bound, its sink is detached and it is released once before binding the new one.
     */
    fun bindRenderer(newRenderer: Renderer, eglContext: Any): Boolean {
        if (renderer === newRenderer && isInitialized && !isReleased && eglContextTag === eglContext) {
            syncAttachment()
            return true
        }

        if (renderer != null && (renderer !== newRenderer || isInitialized)) {
            detachSinkLocked()
            if (isInitialized && !isReleased) {
                renderer?.let(onReleaseRenderer)
            }
            isInitialized = false
        }

        renderer = newRenderer
        eglContextTag = eglContext
        isReleased = false
        val initialized = onInitRenderer(newRenderer, eglContext)
        isInitialized = initialized
        if (initialized) {
            syncAttachment()
        }
        return initialized
    }

    /**
     * Updates whether the underlying SurfaceView is attached, visible, laid out with non-zero
     * bounds, and backed by a valid Surface. Detaches the sink cleanly when [ready] becomes `false`
     * (e.g. `surfaceDestroyed` on minimize) and re-attaches when [ready] becomes `true`.
     */
    fun setViewReady(ready: Boolean) {
        if (isViewReady == ready) {
            if (ready) syncAttachment()
            return
        }
        isViewReady = ready
        if (ready) {
            syncAttachment()
        } else {
            detachSinkLocked()
        }
    }

    /**
     * Updates the active [track] to render. If the renderer is initialized and ready, switches the
     * sink immediately; otherwise retains [track] until both initialization and layout complete.
     */
    fun setVideoTrack(track: Track?) {
        if (desiredTrack === track) {
            syncAttachment()
            return
        }
        desiredTrack = track
        syncAttachment()
    }

    /**
     * Re-initializes the current renderer if [eglContext] changed or [forceReinit] is `true`, then
     * cleanly re-attaches the active track if the view is ready.
     */
    fun rebindForForeground(eglContext: Any, forceReinit: Boolean = false): Boolean {
        val currentRenderer = renderer ?: return false
        val needsReinit = forceReinit || !isInitialized || isReleased || eglContextTag !== eglContext
        if (needsReinit) {
            detachSinkLocked()
            if (isInitialized && !isReleased) {
                onReleaseRenderer(currentRenderer)
            }
            isReleased = false
            eglContextTag = eglContext
            isInitialized = onInitRenderer(currentRenderer, eglContext)
        } else {
            detachSinkLocked()
        }
        if (isInitialized) {
            syncAttachment()
        }
        return isInitialized
    }

    /**
     * Detaches any attached sink and releases the renderer at most once. Idempotent.
     */
    fun release() {
        detachSinkLocked()
        val currentRenderer = renderer
        if (currentRenderer != null && isInitialized && !isReleased) {
            onReleaseRenderer(currentRenderer)
        }
        isReleased = true
        isInitialized = false
        isViewReady = false
        renderer = null
        eglContextTag = null
    }

    private fun syncAttachment() {
        val currentRenderer = renderer
        val target = desiredTrack

        if (currentRenderer == null || !isInitialized || isReleased || !isViewReady || target == null) {
            detachSinkLocked()
            return
        }

        val currentlyAttached = attachedTrack
        if (currentlyAttached === target) {
            onEnableTrack(target)
            return
        }

        if (currentlyAttached != null) {
            onRemoveSink(currentlyAttached, currentRenderer)
            attachedTrack = null
        }

        onEnableTrack(target)
        onAddSink(target, currentRenderer)
        attachedTrack = target
    }

    private fun detachSinkLocked() {
        val currentRenderer = renderer
        val currentTrack = attachedTrack
        if (currentRenderer != null && currentTrack != null) {
            onRemoveSink(currentTrack, currentRenderer)
        }
        attachedTrack = null
    }
}
