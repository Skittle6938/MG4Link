package com.mg4play.carplay.hud

import android.view.Surface

/**
 * Single owner of the ONE [CarPlayClusterBlit] instance for CarPlay's alt screen (`stream 111`),
 * routing decoded frames exclusively to either [OutputOwner.CLUSTER] ([CarPlayClusterMapOverlay])
 * or [OutputOwner.TILE] ([CarPlayProjectionTileService]).
 *
 * Locking hierarchy (deadlock-free):
 * - External callers (`CarPlayProjectionTileService.routeLock`) may acquire [blitOpLock], which
 *   serializes stream start/stop and output attach/detach across blocking EGL calls.
 * - [stateLock] is a strict leaf lock (never held across blocking EGL calls or external callbacks)
 *   so [onBlitFirstFrame] on the EGL `HandlerThread` can never deadlock with `clearOutput()` or
 *   `release()`.
 * - External notifications ([onConsumerVisible], [onFrameStateChanged], [onStreamStateChanged])
 *   are always invoked outside both locks.
 */
class CarPlayClusterStreamRouter(
    private val onConsumerVisible: (Boolean) -> Unit = {},
    private val onFrameStateChanged: (showing: Boolean, width: Int, height: Int, surface: Surface?) -> Unit = { _, _, _, _ -> },
    private val onStreamStateChanged: (active: Boolean) -> Unit = {},
    private val blitFactory: ((
        codecWidth: Int,
        codecHeight: Int,
        cornerRadius: Float,
        edgeFade: Float,
        onShown: (Surface?) -> Unit,
    ) -> BlitHandle)? = null,
) {
    enum class OutputOwner { CLUSTER, TILE }

    interface BlitHandle {
        val hasFrame: Boolean
        fun start(): Surface?
        fun setOutput(surface: Surface): Boolean
        fun isOutputAttached(surface: Surface): Boolean = true
        fun clearOutput()
        fun updateMask(cornerRadius: Float, edgeFade: Float)
        fun release()
    }

    private val blitOpLock = Any()
    private val stateLock = Any()

    @Volatile
    private var blit: BlitHandle? = null
    private var activeGen: Long = 0L
    private var activeOwner: OutputOwner? = null
    private var activeSurface: Surface? = null
    private var activeCodecWidth: Int = 0
    private var activeCodecHeight: Int = 0
    private var activeOnCluster: Boolean = false
    private var activeEdgeFade: Boolean = false
    private var consumerVisibleReported: Boolean = false

    @Volatile
    var isStreamActive: Boolean = false
        private set

    /** Lock-free read of whether the current blit has latched at least one decoded frame. */
    val hasFrame: Boolean
        get() = blit?.hasFrame == true

    val hasActiveOutput: Boolean
        get() = synchronized(stateLock) { isStreamActive && activeOwner != null && activeSurface != null }

    val pictureSize: Pair<Int, Int>
        get() = synchronized(stateLock) { activeCodecWidth to activeCodecHeight }

    fun isAttached(owner: OutputOwner, surface: Surface): Boolean = synchronized(stateLock) {
        isStreamActive && activeOwner == owner && activeSurface === surface
    }

    /**
     * Starts a fresh [CarPlayClusterBlit] for stream `111` and delivers its decoder input
     * [Surface] to [onInputSurface]. Uses zero corner/fade mask when `!onCluster` (launcher tiles
     * clip their own rounded frame) and [CarPlayClusterPolicy.mask] when `onCluster`.
     */
    fun startStream(
        codecWidth: Int,
        codecHeight: Int,
        onCluster: Boolean,
        edgeFade: Boolean,
        onInputSurface: (Surface?) -> Unit,
    ) {
        val (cornerRadius, fadePx) = if (onCluster) {
            CarPlayClusterPolicy.mask(codecWidth, fade = edgeFade)
        } else {
            0f to 0f
        }
        var hadPrevious = false
        var notifyInvisible = false
        var started = false
        synchronized(blitOpLock) {
            val previousBlit = blit
            hadPrevious = previousBlit != null || isStreamActive
            val nextGen = synchronized(stateLock) {
                activeGen++
                activeGen
            }
            if (previousBlit != null) {
                synchronized(stateLock) {
                    isStreamActive = false
                    activeOwner = null
                    activeSurface = null
                    activeCodecWidth = 0
                    activeCodecHeight = 0
                    notifyInvisible = consumerVisibleReported
                    consumerVisibleReported = false
                }
                runCatching { onInputSurface(null) }
                blit = null
                runCatching { previousBlit.clearOutput() }
                runCatching { previousBlit.release() }
            }

            val created = if (blitFactory != null) {
                blitFactory.invoke(codecWidth, codecHeight, cornerRadius, fadePx) { shownSurface ->
                    onBlitFirstFrame(nextGen, shownSurface)
                }
            } else {
                defaultBlitFactory(
                    codecWidth = codecWidth,
                    codecHeight = codecHeight,
                    cornerRadius = cornerRadius,
                    edgeFade = fadePx,
                    onShown = { shownSurface -> onBlitFirstFrame(nextGen, shownSurface) },
                    onAttachFailed = { failedSurface -> onBlitAttachFailed(nextGen, failedSurface) },
                )
            }
            val inputSurface = created.start()
            if (inputSurface == null) {
                runCatching { created.release() }
                synchronized(stateLock) {
                    isStreamActive = false
                    activeOwner = null
                    activeSurface = null
                    activeCodecWidth = 0
                    activeCodecHeight = 0
                }
                runCatching { onInputSurface(null) }
            } else {
                blit = created
                synchronized(stateLock) {
                    activeOwner = null
                    activeSurface = null
                    activeCodecWidth = codecWidth
                    activeCodecHeight = codecHeight
                    activeOnCluster = onCluster
                    activeEdgeFade = edgeFade
                    isStreamActive = true
                }
                runCatching { onInputSurface(inputSurface) }
                started = true
            }
        }
        if (notifyInvisible) {
            runCatching { onConsumerVisible(false) }
        }
        if (started) {
            runCatching { onStreamStateChanged(true) }
        } else if (hadPrevious) {
            runCatching { onFrameStateChanged(false, 0, 0, null) }
            runCatching { onStreamStateChanged(false) }
        }
    }

    /**
     * Synchronously detaches the decoder via `onInputSurface(null)` FIRST, then clears and releases
     * the blit under [blitOpLock], and notifies [onFrameStateChanged] + [onConsumerVisible].
     */
    fun stopStream(onInputSurface: (Surface?) -> Unit = {}) {
        var wasActive = false
        var notifyInvisible = false
        synchronized(blitOpLock) {
            val oldBlit = blit
            synchronized(stateLock) {
                wasActive = isStreamActive || oldBlit != null
                isStreamActive = false
                activeGen++
                activeOwner = null
                activeSurface = null
                activeCodecWidth = 0
                activeCodecHeight = 0
                notifyInvisible = consumerVisibleReported
                consumerVisibleReported = false
            }
            runCatching { onInputSurface(null) }
            blit = null
            if (oldBlit != null) {
                runCatching { oldBlit.clearOutput() }
                runCatching { oldBlit.release() }
            }
        }
        if (wasActive) {
            runCatching { onFrameStateChanged(false, 0, 0, null) }
            runCatching { onStreamStateChanged(false) }
        }
        if (notifyInvisible) {
            runCatching { onConsumerVisible(false) }
        }
    }

    /**
     * Attaches [surface] for [owner] to the active blit. Returns `true` if a frame is already
     * decoded and drawn immediately. Triggers `onConsumerVisible(true)` (`setClusterUiShown(true)`).
     */
    fun attachOutput(owner: OutputOwner, surface: Surface): Boolean {
        if (!surface.isValid) return false
        var drawnNow = false
        var notifyVisible = false
        synchronized(blitOpLock) {
            val currentBlit = blit ?: return false
            val matchesTarget = synchronized(stateLock) {
                if (!isStreamActive) return@synchronized false
                val ok = (owner == OutputOwner.CLUSTER && activeOnCluster) ||
                    (owner == OutputOwner.TILE && !activeOnCluster)
                if (!ok) return@synchronized false
                activeOwner = owner
                activeSurface = surface
                true
            }
            if (!matchesTarget) return false
            drawnNow = currentBlit.setOutput(surface)
            if (!currentBlit.isOutputAttached(surface)) {
                synchronized(stateLock) {
                    if (activeOwner == owner && activeSurface === surface) {
                        activeOwner = null
                        activeSurface = null
                    }
                }
                // Clear any in-flight/late EGL window attach so no orphaned EGLSurface can remain.
                runCatching { currentBlit.clearOutput() }
                return false
            }
            synchronized(stateLock) {
                if (activeOwner == owner && activeSurface === surface && !consumerVisibleReported) {
                    consumerVisibleReported = true
                    notifyVisible = true
                }
            }
        }
        if (notifyVisible) {
            runCatching { onConsumerVisible(true) }
        }
        return drawnNow
    }

    /**
     * Synchronously detaches [owner]'s output surface (`clearOutput()` completes BEFORE returning)
     * and notifies `onConsumerVisible(false)`. If [expectedSurface] is non-null, a newer surface
     * already attached is left untouched.
     */
    fun detachOutput(owner: OutputOwner, expectedSurface: Surface? = null) {
        var notifyInvisible = false
        synchronized(blitOpLock) {
            val shouldDetach = synchronized(stateLock) {
                if (activeOwner != owner) return@synchronized false
                if (expectedSurface != null && activeSurface !== expectedSurface) return@synchronized false
                activeOwner = null
                activeSurface = null
                notifyInvisible = consumerVisibleReported
                consumerVisibleReported = false
                true
            }
            if (shouldDetach) {
                blit?.clearOutput()
            }
        }
        if (notifyInvisible) {
            runCatching { onConsumerVisible(false) }
        }
    }

    /** Live toggle for the instrument-cluster rounded-corner edge fade. Ignored for tile streams. */
    fun updateEdgeFade(onCluster: Boolean, edgeFade: Boolean) {
        synchronized(blitOpLock) {
            val currentBlit = blit ?: return
            val width = synchronized(stateLock) {
                if (!isStreamActive || activeOnCluster != onCluster || activeEdgeFade == edgeFade) {
                    return@synchronized 0
                }
                activeEdgeFade = edgeFade
                activeCodecWidth
            }
            if (width <= 0) return
            val (cornerRadius, fadePx) = if (onCluster) {
                CarPlayClusterPolicy.mask(width, fade = edgeFade)
            } else {
                0f to 0f
            }
            currentBlit.updateMask(cornerRadius, fadePx)
        }
    }

    private fun onBlitFirstFrame(gen: Long, shownSurface: Surface?) {
        if (shownSurface == null) return
        val dims = synchronized(stateLock) {
            if (!isStreamActive || activeGen != gen || activeSurface !== shownSurface) {
                return@synchronized null
            }
            activeCodecWidth to activeCodecHeight
        } ?: return
        runCatching { onFrameStateChanged(true, dims.first, dims.second, shownSurface) }
    }

    private fun onBlitAttachFailed(gen: Long, failedSurface: Surface) {
        var notifyInvisible = false
        val wasActiveForSurface = synchronized(stateLock) {
            if (!isStreamActive || activeGen != gen || activeSurface !== failedSurface) {
                return@synchronized false
            }
            activeOwner = null
            activeSurface = null
            notifyInvisible = consumerVisibleReported
            consumerVisibleReported = false
            true
        }
        if (wasActiveForSurface) {
            runCatching { onFrameStateChanged(false, 0, 0, failedSurface) }
            if (notifyInvisible) {
                runCatching { onConsumerVisible(false) }
            }
        }
    }

    internal fun notifyAttachFailedForTests(surface: Surface) {
        val gen = synchronized(stateLock) { activeGen }
        onBlitAttachFailed(gen, surface)
    }

    private class RealBlitHandle(private val delegate: CarPlayClusterBlit) : BlitHandle {
        override val hasFrame: Boolean
            get() = delegate.hasFrame

        override fun start(): Surface? = delegate.start()
        override fun setOutput(surface: Surface): Boolean = delegate.setOutput(surface)
        override fun isOutputAttached(surface: Surface): Boolean = delegate.isOutputAttached(surface)
        override fun clearOutput() = delegate.clearOutput()
        override fun updateMask(cornerRadius: Float, edgeFade: Float) =
            delegate.updateMask(cornerRadius, edgeFade)

        override fun release() = delegate.release()
    }

    companion object {
        private fun defaultBlitFactory(
            codecWidth: Int,
            codecHeight: Int,
            cornerRadius: Float,
            edgeFade: Float,
            onShown: (Surface?) -> Unit,
            onAttachFailed: (Surface) -> Unit = {},
        ): BlitHandle = RealBlitHandle(
            CarPlayClusterBlit(
                codecWidth = codecWidth,
                codecHeight = codecHeight,
                onShown = onShown,
                cornerRadius = cornerRadius,
                edgeFade = edgeFade,
                onAttachFailed = onAttachFailed,
            ),
        )
    }
}
