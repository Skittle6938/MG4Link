package com.andrerinas.openheadunit.aap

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
import android.view.Surface
import com.andrerinas.openheadunit.utils.AppLog
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * Copies the cluster picture into the tile's surface pixel for pixel (#77): the decoder renders
 * the whole codec frame into [input]; only the area the phone drew in (the tile's exact size,
 * between the declared margins) is drawn on [output], at 1:1, nothing scaled. While the surface
 * has another size than that area (a new tile, until the phone reconnects for it), the area is
 * fitted whole and undistorted, centred on black.
 */
internal class ClusterBlit(
    private val output: Surface,
    private val codecWidth: Int,
    private val codecHeight: Int,
    private val cropLeft: Int,
    private val cropTop: Int,
    private val cropWidth: Int,
    private val cropHeight: Int,
    private val onFirstFrame: () -> Unit,
) {
    private val thread = HandlerThread("cluster-blit").also { it.start() }
    private val handler = Handler(thread.looper)
    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var surface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var program = 0
    private var texture = 0
    private var texture2: SurfaceTexture? = null
    private val matrix = FloatArray(16)
    private var frames = 0
    /** The picture is being fitted to a surface of another size; null before the first frame. */
    private var scaled: Boolean? = null
    @Volatile private var released = false

    /** The surface the decoder renders into; null until [start] has run. */
    @Volatile var input: Surface? = null
        private set

    /** Sets up EGL on its own thread and returns the decoder's surface, or null on failure. */
    fun start(): Surface? {
        val ready = java.util.concurrent.CountDownLatch(1)
        handler.post {
            try { setUp() } catch (e: Exception) {
                AppLog.w("ClusterBlit: could not set up (${e.javaClass.simpleName}: ${e.message})")
                tearDown()
            }
            ready.countDown()
        }
        ready.await(2, java.util.concurrent.TimeUnit.SECONDS)
        return input
    }

    private fun setUp() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        EGL14.eglInitialize(display, version, 0, version, 1)
        val attribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, count, 0)
        val config = configs[0] ?: error("no EGL config")
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        surface = EGL14.eglCreateWindowSurface(display, config, output, intArrayOf(EGL14.EGL_NONE), 0)
        check(surface != EGL14.EGL_NO_SURFACE) { "no window surface" }
        EGL14.eglMakeCurrent(display, surface, surface, context)

        program = program(VERTEX, FRAGMENT)
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        texture = ids[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        val st = SurfaceTexture(texture)
        st.setDefaultBufferSize(codecWidth, codecHeight)
        st.setOnFrameAvailableListener({ draw() }, handler)
        texture2 = st
        input = Surface(st)
        AppLog.i("ClusterBlit: ${cropWidth}x$cropHeight at $cropLeft,$cropTop of ${codecWidth}x$codecHeight, 1:1 (#77)")
    }

    private fun draw() {
        if (released) return
        val st = texture2 ?: return
        try {
            st.updateTexImage()
            st.getTransformMatrix(matrix)
            val size = IntArray(2)
            EGL14.eglQuerySurface(display, surface, EGL14.EGL_WIDTH, size, 0)
            EGL14.eglQuerySurface(display, surface, EGL14.EGL_HEIGHT, size, 1)
            val surfaceWidth = size[0].takeIf { it > 0 } ?: cropWidth
            val surfaceHeight = size[1].takeIf { it > 0 } ?: cropHeight
            val target = ClusterCrop.viewport(surfaceWidth, surfaceHeight, cropWidth, cropHeight)
            if (target.scaled != scaled) {
                scaled = target.scaled
                // Exact copy: nearest texel. Fitted to another size: smoothed.
                val filter = if (target.scaled) GLES20.GL_LINEAR else GLES20.GL_NEAREST
                GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, filter)
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, filter)
                AppLog.i("ClusterBlit: surface ${surfaceWidth}x$surfaceHeight, picture ${cropWidth}x$cropHeight" +
                    if (target.scaled) ", fitted" else ", 1:1")
            }
            GLES20.glViewport(0, 0, surfaceWidth, surfaceHeight)
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            GLES20.glViewport(target.left, target.bottom, target.width, target.height)
            GLES20.glUseProgram(program)
            val uv = ClusterCrop.texCoords(codecWidth, codecHeight, cropLeft, cropTop, cropWidth, cropHeight)
            val position = GLES20.glGetAttribLocation(program, "aPosition")
            val coord = GLES20.glGetAttribLocation(program, "aTexCoord")
            GLES20.glEnableVertexAttribArray(position)
            GLES20.glVertexAttribPointer(position, 2, GLES20.GL_FLOAT, false, 0, floats(QUAD))
            GLES20.glEnableVertexAttribArray(coord)
            GLES20.glVertexAttribPointer(coord, 2, GLES20.GL_FLOAT, false, 0, floats(uv))
            GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(program, "uTexMatrix"), 1, false, matrix, 0)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            EGL14.eglSwapBuffers(display, surface)
            if (frames++ == 0) onFirstFrame()
        } catch (e: Exception) {
            AppLog.w("ClusterBlit: draw failed (${e.message})")
        }
    }

    /** Stops drawing and frees EGL; synchronous, so the tile's surface may go once it returns. */
    fun release() {
        released = true
        val done = java.util.concurrent.CountDownLatch(1)
        handler.post { tearDown(); done.countDown() }
        done.await(1, java.util.concurrent.TimeUnit.SECONDS)
        thread.quitSafely()
    }

    private fun tearDown() {
        runCatching { input?.release() }
        runCatching { texture2?.release() }
        input = null
        texture2 = null
        if (display != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface)
            if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
            EGL14.eglTerminate(display)
        }
        display = EGL14.EGL_NO_DISPLAY
        surface = EGL14.EGL_NO_SURFACE
        context = EGL14.EGL_NO_CONTEXT
    }

    private fun program(vertex: String, fragment: String): Int {
        fun shader(type: Int, source: String) = GLES20.glCreateShader(type).also {
            GLES20.glShaderSource(it, source)
            GLES20.glCompileShader(it)
        }
        return GLES20.glCreateProgram().also {
            GLES20.glAttachShader(it, shader(GLES20.GL_VERTEX_SHADER, vertex))
            GLES20.glAttachShader(it, shader(GLES20.GL_FRAGMENT_SHADER, fragment))
            GLES20.glLinkProgram(it)
        }
    }

    private fun floats(values: FloatArray): FloatBuffer = ByteBuffer.allocateDirect(values.size * 4)
        .order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(values); position(0) }

    private companion object {
        val QUAD = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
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
            void main() { gl_FragColor = texture2D(sTexture, vTexCoord); }"""
    }
}

/** Where the phone's picture is in the codec frame, and where it goes on the tile's surface. */
internal object ClusterCrop {
    /** GL viewport: [left] and [bottom] from the surface's bottom-left corner. */
    data class Viewport(val left: Int, val bottom: Int, val width: Int, val height: Int, val scaled: Boolean)

    /**
     * The picture on a surface: 1:1 when both have the same size, else as large as fits with one
     * scale for both axes, centred. Never stretched, never cut.
     */
    fun viewport(surfaceWidth: Int, surfaceHeight: Int, pictureWidth: Int, pictureHeight: Int): Viewport {
        if (surfaceWidth == pictureWidth && surfaceHeight == pictureHeight || pictureWidth <= 0 || pictureHeight <= 0) {
            return Viewport(0, 0, surfaceWidth, surfaceHeight, false)
        }
        // Compare as fractions: no rounding in the choice of the limiting side.
        val widthLimits = surfaceWidth.toLong() * pictureHeight <= surfaceHeight.toLong() * pictureWidth
        val width = if (widthLimits) surfaceWidth else Math.round(pictureWidth.toDouble() * surfaceHeight / pictureHeight).toInt()
        val height = if (widthLimits) Math.round(pictureHeight.toDouble() * surfaceWidth / pictureWidth).toInt() else surfaceHeight
        return Viewport((surfaceWidth - width) / 2, (surfaceHeight - height) / 2, width, height, true)
    }

    /** Texture coordinates of a crop rectangle in a frame, bottom-left origin as SurfaceTexture expects. */
    fun texCoords(width: Int, height: Int, left: Int, top: Int, cropW: Int, cropH: Int): FloatArray {
        val u0 = left.toFloat() / width
        val u1 = (left + cropW).toFloat() / width
        val v0 = 1f - (top + cropH).toFloat() / height
        val v1 = 1f - top.toFloat() / height
        // Strip order matching the quad: bottom-left, bottom-right, top-left, top-right.
        return floatArrayOf(u0, v0, u1, v0, u0, v1, u1, v1)
    }
}
