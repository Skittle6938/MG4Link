package com.mg4play.carplay.hud

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * EGL / OpenGL ES 2.0 blitter copying CarPlay's instrument-cluster H.264 stream (`stream 111`)
 * into the `260×260` translucent `SurfaceView` on MG4 `display 1`, applying rounded corners and
 * an eased transparent edge fade in a single fragment pass.
 *
 * The decoder renders into [input] (`SurfaceTexture`) for the full lifetime of stream `111`, so
 * showing or hiding the cluster overlay never restarts `MediaCodec` and re-attaching the overlay
 * displays the last decoded frame immediately.
 */
class CarPlayClusterBlit(
    private val codecWidth: Int,
    private val codecHeight: Int,
    private var cropLeft: Int = 0,
    private var cropTop: Int = 0,
    private var cropWidth: Int = codecWidth,
    private var cropHeight: Int = codecHeight,
    private val onShown: (Surface?) -> Unit = {},
    @Volatile private var cornerRadius: Float = 0f,
    @Volatile private var edgeFade: Float = 0f,
    private val onAttachFailed: (Surface) -> Unit = {},
) {
    private val thread = HandlerThread("carplay-cluster-blit").also { it.start() }
    private val handler = Handler(thread.looper)

    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglInitialized = false
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var config: EGLConfig? = null
    private var offscreen: EGLSurface = EGL14.EGL_NO_SURFACE
    private var window: EGLSurface = EGL14.EGL_NO_SURFACE
    private var attachedSurface: Surface? = null
    @Volatile private var outputAttachedSurface: Surface? = null

    private var program = 0
    private var positionLocation = 0
    private var coordLocation = 0
    private var matrixLocation = 0
    private var rectLocation = 0
    private var radiusLocation = 0
    private var fadeLocation = 0
    private var textureId = 0
    private var texture: SurfaceTexture? = null
    private val matrix = FloatArray(16)
    private val quadVertices = floats(QUAD)
    private val pictureCoords = floats(
        CarPlayClusterCrop.texCoords(codecWidth, codecHeight, cropLeft, cropTop, cropWidth, cropHeight),
    )
    private val surfaceSize = IntArray(2)
    private var shownOnWindow = false
    private var scaled: Boolean? = null

    @Volatile
    private var released = false

    /** True once at least one frame has been latched from the decoder. */
    @Volatile
    var hasFrame: Boolean = false
        private set

    /** Decoder input surface; non-null after [start] succeeds. */
    @Volatile
    var input: Surface? = null
        private set

    /** Initializes EGL on its dedicated thread and returns the decoder input [Surface], or null on failure. */
    fun start(): Surface? {
        if (released) return null
        val ready = CountDownLatch(1)
        handler.post {
            try {
                setUp()
            } catch (e: Exception) {
                Log.w(TAG, "Could not set up EGL blit: ${e.javaClass.simpleName}: ${e.message}")
                tearDown()
            }
            ready.countDown()
        }
        awaitUninterruptibly(ready, START_WAIT_MS)
        return input
    }

    /**
     * Attaches the cluster overlay [Surface] synchronously on the EGL thread.
     *
     * Returns `true` only after `eglCreateWindowSurface` + `eglMakeCurrent` succeed AND a decoded
     * frame has actually been swapped onto [surface]. If the bounded wait times out, the posted
     * attach is cancelled so a late `attachWindow()` can never bind an orphaned `EGLSurface`.
     */
    fun setOutput(surface: Surface): Boolean {
        if (released) return false
        val done = CountDownLatch(1)
        val drawn = AtomicBoolean(false)
        val cancelled = AtomicBoolean(false)
        val posted = handler.post {
            try {
                if (cancelled.get()) return@post
                val ok = attachWindow(surface, cancelled)
                if (cancelled.get()) {
                    detachWindow()
                    return@post
                }
                drawn.set(ok)
            } finally {
                done.countDown()
            }
        }
        if (!posted) return false
        val completed = awaitUninterruptibly(done, ATTACH_WAIT_MS)
        if (!completed) {
            cancelled.set(true)
            if (outputAttachedSurface === surface) {
                clearOutput()
            }
            return false
        }
        return drawn.get()
    }

    /** True when [surface] is currently attached to a live EGL window surface. */
    fun isOutputAttached(surface: Surface): Boolean =
        !released && outputAttachedSurface === surface

    /** Synchronously detaches the output surface so nothing renders onto it after this returns. */
    fun clearOutput() {
        if (released) return
        val done = CountDownLatch(1)
        handler.post {
            detachWindow()
            done.countDown()
        }
        awaitUninterruptibly(done, DETACH_WAIT_MS)
    }

    /** Updates rounded-corner and edge-fade mask dimensions live (in picture pixels). */
    fun updateMask(cornerRadius: Float, edgeFade: Float) {
        if (released) return
        handler.post {
            if (released) return@post
            if (this.cornerRadius == cornerRadius && this.edgeFade == edgeFade) return@post
            this.cornerRadius = cornerRadius
            this.edgeFade = edgeFade
            if (window != EGL14.EGL_NO_SURFACE && hasFrame) draw()
        }
    }

    /** Synchronously releases EGL resources and quits the blit thread. */
    fun release() {
        if (released) return
        released = true
        val done = CountDownLatch(1)
        handler.post {
            tearDown()
            done.countDown()
        }
        awaitUninterruptibly(done, RELEASE_WAIT_MS)
        thread.quitSafely()
    }

    private fun setUp() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(display != EGL14.EGL_NO_DISPLAY) { "no EGL display" }
        val version = IntArray(2)
        check(EGL14.eglInitialize(display, version, 0, version, 1)) { "eglInitialize failed" }
        eglInitialized = true
        val attribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, count, 0)
        val chosen = configs[0] ?: error("no EGL config")
        config = chosen
        context = EGL14.eglCreateContext(
            display,
            chosen,
            EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE),
            0,
        )
        check(context != EGL14.EGL_NO_CONTEXT) { "no EGL context" }
        offscreen = EGL14.eglCreatePbufferSurface(
            display,
            chosen,
            intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE),
            0,
        )
        check(offscreen != EGL14.EGL_NO_SURFACE) { "no offscreen surface" }
        check(EGL14.eglMakeCurrent(display, offscreen, offscreen, context)) { "context not current" }

        program = compileProgram("picture", CarPlayClusterShaders.VERTEX, CarPlayClusterShaders.FRAGMENT)
        check(program != 0) { "cluster picture shaders did not compile" }
        positionLocation = GLES20.glGetAttribLocation(program, "aPosition")
        coordLocation = GLES20.glGetAttribLocation(program, "aTexCoord")
        matrixLocation = GLES20.glGetUniformLocation(program, "uTexMatrix")
        rectLocation = GLES20.glGetUniformLocation(program, "uRect")
        radiusLocation = GLES20.glGetUniformLocation(program, "uRadius")
        fadeLocation = GLES20.glGetUniformLocation(program, "uFade")

        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        textureId = ids[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        filter(GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        val st = SurfaceTexture(textureId)
        st.setDefaultBufferSize(codecWidth, codecHeight)
        st.setOnFrameAvailableListener({ onFrame() }, handler)
        texture = st
        input = Surface(st)
        Log.i(
            TAG,
            "Ready: ${cropWidth}x$cropHeight of ${codecWidth}x$codecHeight " +
                "(corners=${cornerRadius}px, fade=${edgeFade}px)",
        )
    }

    private fun attachWindow(surface: Surface, cancelled: AtomicBoolean): Boolean {
        if (released || cancelled.get() || display == EGL14.EGL_NO_DISPLAY || !eglInitialized) {
            if (!cancelled.get()) onAttachFailed(surface)
            return false
        }
        detachWindow()
        val chosen = config
        if (!surface.isValid || chosen == null) {
            onAttachFailed(surface)
            return false
        }
        val created = try {
            EGL14.eglCreateWindowSurface(display, chosen, surface, intArrayOf(EGL14.EGL_NONE), 0)
        } catch (e: Exception) {
            Log.w(TAG, "Output surface refused: ${e.message}")
            EGL14.EGL_NO_SURFACE
        }
        if (created == EGL14.EGL_NO_SURFACE) {
            Log.w(TAG, "No window surface (EGL error 0x${Integer.toHexString(EGL14.eglGetError())})")
            onAttachFailed(surface)
            return false
        }
        window = created
        attachedSurface = surface
        shownOnWindow = false
        scaled = null
        if (cancelled.get() || !EGL14.eglMakeCurrent(display, window, window, context)) {
            if (!cancelled.get()) {
                Log.w(TAG, "Could not make output surface current")
                onAttachFailed(surface)
            }
            detachWindow()
            return false
        }
        if (cancelled.get()) {
            detachWindow()
            return false
        }
        outputAttachedSurface = surface
        if (hasFrame) {
            draw()
            if (cancelled.get()) {
                detachWindow()
                return false
            }
            return shownOnWindow && outputAttachedSurface === surface
        }
        return false
    }

    private fun detachWindow() {
        attachedSurface = null
        outputAttachedSurface = null
        if (window == EGL14.EGL_NO_SURFACE) return
        if (eglInitialized && display != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(display, offscreen, offscreen, context)
            EGL14.eglDestroySurface(display, window)
        }
        window = EGL14.EGL_NO_SURFACE
    }

    private fun onFrame() {
        if (released) return
        val st = texture ?: return
        try {
            st.updateTexImage()
            st.getTransformMatrix(matrix)
            hasFrame = true
            if (window != EGL14.EGL_NO_SURFACE) draw()
        } catch (e: Exception) {
            Log.w(TAG, "Frame update failed: ${e.message}")
        }
    }

    private fun draw() {
        try {
            EGL14.eglQuerySurface(display, window, EGL14.EGL_WIDTH, surfaceSize, 0)
            EGL14.eglQuerySurface(display, window, EGL14.EGL_HEIGHT, surfaceSize, 1)
            val surfaceWidth = surfaceSize[0].takeIf { it > 0 } ?: cropWidth
            val surfaceHeight = surfaceSize[1].takeIf { it > 0 } ?: cropHeight
            val target = CarPlayClusterCrop.viewport(surfaceWidth, surfaceHeight, cropWidth, cropHeight)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
            if (target.scaled != scaled) {
                scaled = target.scaled
                filter(if (target.scaled) GLES20.GL_LINEAR else GLES20.GL_NEAREST)
            }
            GLES20.glViewport(0, 0, surfaceWidth, surfaceHeight)
            GLES20.glClearColor(0f, 0f, 0f, if (cornerRadius > 0f) 0f else 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            GLES20.glViewport(target.left, target.bottom, target.width, target.height)
            drawQuad(target)
            if (!EGL14.eglSwapBuffers(display, window)) {
                Log.w(TAG, "Output surface gone (EGL error 0x${Integer.toHexString(EGL14.eglGetError())})")
                val failedSurface = attachedSurface
                detachWindow()
                failedSurface?.let(onAttachFailed)
                return
            }
            if (!shownOnWindow) {
                shownOnWindow = true
                onShown(attachedSurface)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Draw failed: ${e.message}")
        }
    }

    private fun drawQuad(target: CarPlayClusterCrop.Viewport) {
        GLES20.glUseProgram(program)
        GLES20.glEnableVertexAttribArray(positionLocation)
        GLES20.glVertexAttribPointer(positionLocation, 2, GLES20.GL_FLOAT, false, 0, quadVertices)
        GLES20.glEnableVertexAttribArray(coordLocation)
        GLES20.glVertexAttribPointer(coordLocation, 2, GLES20.GL_FLOAT, false, 0, pictureCoords)
        GLES20.glUniformMatrix4fv(matrixLocation, 1, false, matrix, 0)
        if (cornerRadius > 0f) {
            val scale = target.width / cropWidth.toFloat()
            GLES20.glUniform4f(
                rectLocation,
                target.left.toFloat(),
                target.bottom.toFloat(),
                target.width.toFloat(),
                target.height.toFloat(),
            )
            GLES20.glUniform1f(radiusLocation, cornerRadius * scale)
            GLES20.glUniform1f(fadeLocation, edgeFade * scale)
        } else {
            GLES20.glUniform4f(rectLocation, 0f, 0f, 1f, 1f)
            GLES20.glUniform1f(radiusLocation, 0f)
            GLES20.glUniform1f(fadeLocation, 0f)
        }
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun filter(mode: Int) {
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, mode)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, mode)
    }

    private fun tearDown() {
        attachedSurface = null
        outputAttachedSurface = null
        runCatching { input?.release() }
        runCatching { texture?.release() }
        input = null
        texture = null
        hasFrame = false
        if (display != EGL14.EGL_NO_DISPLAY && eglInitialized) {
            if (offscreen != EGL14.EGL_NO_SURFACE && context != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglMakeCurrent(display, offscreen, offscreen, context)
                if (program != 0) {
                    GLES20.glDeleteProgram(program)
                    program = 0
                }
                if (textureId != 0) {
                    GLES20.glDeleteTextures(1, intArrayOf(textureId), 0)
                    textureId = 0
                }
            }
            EGL14.eglMakeCurrent(
                display,
                EGL14.EGL_NO_SURFACE,
                EGL14.EGL_NO_SURFACE,
                EGL14.EGL_NO_CONTEXT,
            )
            if (window != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, window)
            if (offscreen != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, offscreen)
            if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
            EGL14.eglTerminate(display)
        }
        eglInitialized = false
        display = EGL14.EGL_NO_DISPLAY
        window = EGL14.EGL_NO_SURFACE
        offscreen = EGL14.EGL_NO_SURFACE
        context = EGL14.EGL_NO_CONTEXT
        config = null
    }

    private fun compileProgram(name: String, vertex: String, fragment: String): Int {
        val status = IntArray(1)
        fun compileShader(type: Int, source: String): Int {
            val id = GLES20.glCreateShader(type)
            GLES20.glShaderSource(id, source)
            GLES20.glCompileShader(id)
            GLES20.glGetShaderiv(id, GLES20.GL_COMPILE_STATUS, status, 0)
            if (status[0] != 0) return id
            val kind = if (type == GLES20.GL_VERTEX_SHADER) "vertex" else "fragment"
            Log.e(TAG, "Driver refused $name $kind shader: ${GLES20.glGetShaderInfoLog(id).trim()}")
            GLES20.glDeleteShader(id)
            return 0
        }
        val vertexShader = compileShader(GLES20.GL_VERTEX_SHADER, vertex)
        val fragmentShader = compileShader(GLES20.GL_FRAGMENT_SHADER, fragment)
        if (vertexShader == 0 || fragmentShader == 0) {
            if (vertexShader != 0) GLES20.glDeleteShader(vertexShader)
            if (fragmentShader != 0) GLES20.glDeleteShader(fragmentShader)
            return 0
        }
        val id = GLES20.glCreateProgram()
        GLES20.glAttachShader(id, vertexShader)
        GLES20.glAttachShader(id, fragmentShader)
        GLES20.glLinkProgram(id)
        GLES20.glDeleteShader(vertexShader)
        GLES20.glDeleteShader(fragmentShader)
        GLES20.glGetProgramiv(id, GLES20.GL_LINK_STATUS, status, 0)
        if (status[0] != 0) return id
        Log.e(TAG, "Driver refused $name program: ${GLES20.glGetProgramInfoLog(id).trim()}")
        GLES20.glDeleteProgram(id)
        return 0
    }

    private fun awaitUninterruptibly(latch: CountDownLatch, timeoutMs: Long): Boolean {
        val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        var interrupted = false
        try {
            while (true) {
                val remainingNs = deadlineNs - System.nanoTime()
                if (remainingNs <= 0L) return false
                try {
                    return latch.await(remainingNs, TimeUnit.NANOSECONDS)
                } catch (_: InterruptedException) {
                    interrupted = true
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    private companion object {
        const val TAG = "MG4PlayClusterBlit"
        const val START_WAIT_MS = 2_000L
        const val ATTACH_WAIT_MS = 250L
        const val DETACH_WAIT_MS = 250L
        const val RELEASE_WAIT_MS = 1_000L
        val QUAD = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)

        fun floats(values: FloatArray): FloatBuffer = ByteBuffer.allocateDirect(values.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(values)
                position(0)
            }
    }
}

/**
 * GLSL ES 1.00 shaders for [CarPlayClusterBlit], exposed for unit-test keyword hygiene checks
 * (avoiding GLSL ES reserved words such as `half` that the MG4 GPU driver rejects at runtime).
 */
object CarPlayClusterShaders {
    const val VERTEX = """
        attribute vec4 aPosition;
        attribute vec4 aTexCoord;
        uniform mat4 uTexMatrix;
        varying vec2 vTexCoord;
        void main() {
            gl_Position = aPosition;
            vTexCoord = (uTexMatrix * aTexCoord).xy;
        }"""

    const val FRAGMENT = """
        #extension GL_OES_EGL_image_external : require
        precision mediump float;
        varying vec2 vTexCoord;
        uniform samplerExternalOES sTexture;
        uniform vec4 uRect;
        uniform float uRadius;
        uniform float uFade;
        void main() {
            vec4 col = texture2D(sTexture, vTexCoord);
            if (uRadius > 0.0) {
                vec2 halfSize = uRect.zw * 0.5;
                vec2 q = abs(gl_FragCoord.xy - uRect.xy - halfSize) - (halfSize - vec2(uRadius));
                float dist = length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - uRadius;
                float mask = uFade > 0.0 ? clamp((dist + uFade) / uFade, 0.0, 1.0) : clamp(dist + 0.5, 0.0, 1.0);
                if (uFade > 0.0) mask = mask * mask * (3.0 - 2.0 * mask);
                float keep = 1.0 - mask;
                col = vec4(col.rgb * keep, col.a * keep);
            }
            gl_FragColor = col;
        }"""

    val ALL: Map<String, String> = mapOf(
        "VERTEX" to VERTEX,
        "FRAGMENT" to FRAGMENT,
    )
}

/** Viewport fitting and texture-coordinate helpers for [CarPlayClusterBlit]. */
object CarPlayClusterCrop {
    data class Viewport(
        val left: Int,
        val bottom: Int,
        val width: Int,
        val height: Int,
        val scaled: Boolean,
    )

    fun viewport(
        surfaceWidth: Int,
        surfaceHeight: Int,
        pictureWidth: Int,
        pictureHeight: Int,
    ): Viewport {
        if ((surfaceWidth == pictureWidth && surfaceHeight == pictureHeight) ||
            pictureWidth <= 0 || pictureHeight <= 0
        ) {
            return Viewport(0, 0, surfaceWidth, surfaceHeight, scaled = false)
        }
        val widthLimits = surfaceWidth.toLong() * pictureHeight <= surfaceHeight.toLong() * pictureWidth
        val width = if (widthLimits) {
            surfaceWidth
        } else {
            Math.round(pictureWidth.toDouble() * surfaceHeight / pictureHeight).toInt()
        }
        val height = if (widthLimits) {
            Math.round(pictureHeight.toDouble() * surfaceWidth / pictureWidth).toInt()
        } else {
            surfaceHeight
        }
        return Viewport(
            left = (surfaceWidth - width) / 2,
            bottom = (surfaceHeight - height) / 2,
            width = width,
            height = height,
            scaled = true,
        )
    }

    fun texCoords(
        width: Int,
        height: Int,
        left: Int,
        top: Int,
        cropW: Int,
        cropH: Int,
    ): FloatArray {
        val u0 = left.toFloat() / width
        val u1 = (left + cropW).toFloat() / width
        val v0 = 1f - (top + cropH).toFloat() / height
        val v1 = 1f - top.toFloat() / height
        return floatArrayOf(u0, v0, u1, v0, u0, v1, u1, v1)
    }
}
