package com.andrerinas.openheadunit.aap

import android.graphics.Bitmap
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
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Copies the cluster picture into the tile's surface pixel for pixel (#77).
 *
 * The decoder renders every whole codec frame into [input], for the whole session. Only the area
 * the phone drew in (the tile's exact size, between the declared margins) is drawn on the tile, at
 * 1:1, nothing scaled. While the tile's surface has another size than that area (a new tile, until
 * the phone reconnects for it), the area is fitted whole and undistorted, centred on black.
 *
 * The last frame stays in the texture: a surface lent later gets the picture at once, without
 * waiting for the phone to send a new frame, and the decoder's output never moves.
 */
internal class ClusterBlit(
    private val codecWidth: Int,
    private val codecHeight: Int,
    private val cropLeft: Int,
    private val cropTop: Int,
    private val cropWidth: Int,
    private val cropHeight: Int,
    /** A picture was drawn on a surface for the first time since it was lent. */
    private val onShown: () -> Unit,
    /** The battery-at-arrival label's text, read every second; null for none (#86). */
    private val label: () -> com.andrerinas.openheadunit.hud.ArrivalBattery.Label? = { null },
    /** How much larger than its design the label is drawn (see ArrivalBattery.scale). */
    private val labelScale: Float = 1f,
    /** Rounded corners for the picture, in picture pixels; 0 for square ones (#86). */
    private val cornerRadius: Float = 0f,
    /** How far in, in picture pixels, the picture's edges fade to black; 0 for none (#86). */
    private val edgeFade: Float = 0f,
) {
    private val thread = HandlerThread("cluster-blit").also { it.start() }
    private val handler = Handler(thread.looper)
    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var config: EGLConfig? = null
    /** Keeps the context current while no tile is lent. */
    private var offscreen: EGLSurface = EGL14.EGL_NO_SURFACE
    private var window: EGLSurface = EGL14.EGL_NO_SURFACE
    private var program = 0
    private var positionLocation = 0
    private var coordLocation = 0
    private var matrixLocation = 0
    private var textureId = 0
    private var texture: SurfaceTexture? = null
    private val matrix = FloatArray(16)
    private val quadVertices = floats(QUAD)
    private val pictureCoords = floats(ClusterCrop.texCoords(codecWidth, codecHeight, cropLeft, cropTop, cropWidth, cropHeight))
    private val frameCoords = floats(FULL)
    private val surfaceSize = IntArray(2)
    private var labelProgram = 0
    private var labelPositionLocation = 0
    private var labelCoordLocation = 0
    private var labelTexture = 0
    private var labelText: com.andrerinas.openheadunit.hud.ArrivalBattery.Label? = null
    private var labelWidth = 0
    private var labelHeight = 0
    private val labelCoords = floats(FLIPPED)
    private var cornerProgram = 0
    private var cornerPositionLocation = 0
    private var cornerRectLocation = 0
    private var cornerRadiusLocation = 0
    private var cornerFadeLocation = 0
    private var shownOnWindow = false
    /** The picture is being fitted to a surface of another size; null before the first draw on it. */
    private var scaled: Boolean? = null
    @Volatile private var released = false

    /** A frame has been decoded: a surface lent now gets a picture at once. */
    @Volatile var hasFrame = false
        private set

    /** The surface the decoder renders into; null until [start] has run. */
    @Volatile var input: Surface? = null
        private set

    /** Sets up EGL on its own thread and returns the decoder's surface, or null on failure. */
    fun start(): Surface? {
        val ready = CountDownLatch(1)
        handler.post {
            try { setUp() } catch (e: Exception) {
                AppLog.w("ClusterBlit: could not set up (${e.javaClass.simpleName}: ${e.message})")
                tearDown()
            }
            ready.countDown()
        }
        ready.await(2, TimeUnit.SECONDS)
        return input
    }

    private fun setUp() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        EGL14.eglInitialize(display, version, 0, version, 1)
        val attribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, count, 0)
        val chosen = configs[0] ?: error("no EGL config")
        config = chosen
        context = EGL14.eglCreateContext(display, chosen, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        offscreen = EGL14.eglCreatePbufferSurface(display, chosen,
            intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
        check(offscreen != EGL14.EGL_NO_SURFACE) { "no off-screen surface" }
        check(EGL14.eglMakeCurrent(display, offscreen, offscreen, context)) { "context not current" }

        program = program("picture", ClusterShaders.VERTEX, ClusterShaders.FRAGMENT)
        check(program != 0) { "the picture's shaders do not compile" }
        positionLocation = GLES20.glGetAttribLocation(program, "aPosition")
        coordLocation = GLES20.glGetAttribLocation(program, "aTexCoord")
        matrixLocation = GLES20.glGetUniformLocation(program, "uTexMatrix")
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        textureId = ids[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        filter(GLES20.GL_NEAREST)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        val st = SurfaceTexture(textureId)
        st.setDefaultBufferSize(codecWidth, codecHeight)
        st.setOnFrameAvailableListener({ onFrame() }, handler)
        texture = st
        input = Surface(st)
        AppLog.i("ClusterBlit: ${cropWidth}x$cropHeight at $cropLeft,$cropTop of ${codecWidth}x$codecHeight (#77)")

        // Without their program the corners or the label are left out; the picture still shows.
        cornerProgram = program("corner", ClusterShaders.CORNER_VERTEX, ClusterShaders.CORNER_FRAGMENT)
        if (cornerProgram != 0) {
            cornerPositionLocation = GLES20.glGetAttribLocation(cornerProgram, "aPosition")
            cornerRectLocation = GLES20.glGetUniformLocation(cornerProgram, "uRect")
            cornerRadiusLocation = GLES20.glGetUniformLocation(cornerProgram, "uRadius")
            cornerFadeLocation = GLES20.glGetUniformLocation(cornerProgram, "uFade")
        }
        labelProgram = program("label", ClusterShaders.LABEL_VERTEX, ClusterShaders.LABEL_FRAGMENT)
        if (labelProgram != 0) {
            labelPositionLocation = GLES20.glGetAttribLocation(labelProgram, "aPosition")
            labelCoordLocation = GLES20.glGetAttribLocation(labelProgram, "aTexCoord")
        }
        if (cornerRadius > 0f) {
            AppLog.i("ClusterBlit: corners $cornerRadius px, edge fade $edgeFade px, " +
                "shader ${if (cornerProgram != 0) "ready" else "refused"} (#86)")
        }
        val labelIds = IntArray(1)
        GLES20.glGenTextures(1, labelIds, 0)
        labelTexture = labelIds[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, labelTexture)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        handler.post(labelTick)
    }

    /** Reads the label's text every second; a new one is drawn at once, without waiting for a frame. */
    private val labelTick: Runnable = object : Runnable {
        override fun run() {
            if (released) return
            val text = runCatching { label() }.getOrNull()
            if (text != labelText) {
                labelText = text
                if (text != null) uploadLabel(text)
                if (window != EGL14.EGL_NO_SURFACE && hasFrame) draw()
            }
            handler.postDelayed(this, LABEL_TICK_MS)
        }
    }

    private fun uploadLabel(text: com.andrerinas.openheadunit.hud.ArrivalBattery.Label) {
        val bitmap = com.andrerinas.openheadunit.hud.ArrivalBattery.bitmap(text.text, labelScale, text.percent)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, labelTexture)
        android.opengl.GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0)
        labelWidth = bitmap.width
        labelHeight = bitmap.height
        bitmap.recycle()
    }

    /** The label over the bottom right of the picture's area, blended (the bitmap is premultiplied). */
    /**
     * Rounds the picture's corners (#86): outside each corner's arc the picture is wiped back to the
     * surface's transparent background, with a one-pixel soft edge, and the fade does the same over
     * its width. Transparent rather than black: where the car composes the surface with its alpha,
     * the map then melts into the cluster's own backlit grey (black drew a darker frame round it);
     * where it does not, it shows as black, as before. Drawn over the picture's area only.
     */
    private fun drawCorners(target: ClusterCrop.Viewport) {
        if (cornerRadius <= 0f || cornerProgram == 0) return
        val radius = cornerRadius * target.width / cropWidth.toFloat()
        GLES20.glViewport(target.left, target.bottom, target.width, target.height)
        GLES20.glEnable(GLES20.GL_BLEND)
        // Colour and alpha both scaled by 1 - mask: premultiplied, the picture fades to nothing.
        GLES20.glBlendFunc(GLES20.GL_ZERO, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        GLES20.glUseProgram(cornerProgram)
        GLES20.glUniform4f(cornerRectLocation, target.left.toFloat(), target.bottom.toFloat(),
            target.width.toFloat(), target.height.toFloat())
        GLES20.glUniform1f(cornerRadiusLocation, radius)
        GLES20.glUniform1f(cornerFadeLocation, edgeFade * target.width / cropWidth.toFloat())
        GLES20.glEnableVertexAttribArray(cornerPositionLocation)
        GLES20.glVertexAttribPointer(cornerPositionLocation, 2, GLES20.GL_FLOAT, false, 0, quadVertices)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisable(GLES20.GL_BLEND)
    }

    private fun drawLabel(target: ClusterCrop.Viewport) {
        if (labelText == null || labelWidth == 0 || labelProgram == 0) return
        val at = com.andrerinas.openheadunit.hud.ArrivalBattery.placement(target.left, target.bottom, target.width,
            labelWidth, labelHeight, labelScale, target.width / cropWidth.toFloat())
        GLES20.glViewport(at[0], at[1], at[2], at[3])
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        GLES20.glUseProgram(labelProgram)
        GLES20.glEnableVertexAttribArray(labelPositionLocation)
        GLES20.glVertexAttribPointer(labelPositionLocation, 2, GLES20.GL_FLOAT, false, 0, quadVertices)
        GLES20.glEnableVertexAttribArray(labelCoordLocation)
        GLES20.glVertexAttribPointer(labelCoordLocation, 2, GLES20.GL_FLOAT, false, 0, labelCoords)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, labelTexture)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisable(GLES20.GL_BLEND)
    }

    private fun filter(mode: Int) {
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, mode)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, mode)
    }

    /**
     * The surface to draw on from now. Returns at once; the frame already decoded, if any, is drawn
     * on it right after. True when there is such a frame.
     */
    fun setOutput(surface: Surface): Boolean {
        if (released) return false
        handler.post { attachWindow(surface) }
        return hasFrame
    }

    /** Stops drawing on the surface. Once this returns nothing renders on it any more. */
    fun clearOutput() {
        if (released) return
        val done = CountDownLatch(1)
        handler.post { detachWindow(); done.countDown() }
        done.await(DETACH_WAIT_MS, TimeUnit.MILLISECONDS)
    }

    private fun attachWindow(surface: Surface) {
        if (released || display == EGL14.EGL_NO_DISPLAY) return
        detachWindow()
        val chosen = config
        if (!surface.isValid || chosen == null) return
        val created = try {
            EGL14.eglCreateWindowSurface(display, chosen, surface, intArrayOf(EGL14.EGL_NONE), 0)
        } catch (e: Exception) {
            AppLog.w("ClusterBlit: the tile's surface was refused (${e.message})")
            EGL14.EGL_NO_SURFACE
        }
        if (created == EGL14.EGL_NO_SURFACE) {
            AppLog.w("ClusterBlit: no window surface on the tile (EGL error 0x${Integer.toHexString(EGL14.eglGetError())})")
            return
        }
        window = created
        shownOnWindow = false
        scaled = null
        if (!EGL14.eglMakeCurrent(display, window, window, context)) {
            AppLog.w("ClusterBlit: could not draw on the tile's surface")
            detachWindow()
            return
        }
        if (hasFrame) draw()
    }

    private fun detachWindow() {
        if (window == EGL14.EGL_NO_SURFACE) return
        EGL14.eglMakeCurrent(display, offscreen, offscreen, context)
        EGL14.eglDestroySurface(display, window)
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
            AppLog.w("ClusterBlit: frame failed (${e.message})")
        }
    }

    /** The picture on the tile's surface: 1:1 when it has the picture's size, fitted otherwise. */
    private fun draw() {
        try {
            EGL14.eglQuerySurface(display, window, EGL14.EGL_WIDTH, surfaceSize, 0)
            EGL14.eglQuerySurface(display, window, EGL14.EGL_HEIGHT, surfaceSize, 1)
            val surfaceWidth = surfaceSize[0].takeIf { it > 0 } ?: cropWidth
            val surfaceHeight = surfaceSize[1].takeIf { it > 0 } ?: cropHeight
            val target = ClusterCrop.viewport(surfaceWidth, surfaceHeight, cropWidth, cropHeight)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
            if (target.scaled != scaled) {
                scaled = target.scaled
                // Exact copy: nearest texel. Fitted to another size: smoothed.
                filter(if (target.scaled) GLES20.GL_LINEAR else GLES20.GL_NEAREST)
                ClusterLog.i("surface ${surfaceWidth}x$surfaceHeight, picture ${cropWidth}x$cropHeight" +
                    if (target.scaled) ": fitted whole, one scale" else ": 1:1")
            }
            GLES20.glViewport(0, 0, surfaceWidth, surfaceHeight)
            // Transparent round the picture on the cluster (see drawCorners); black in an app's tile.
            GLES20.glClearColor(0f, 0f, 0f, if (cornerRadius > 0f) 0f else 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            GLES20.glViewport(target.left, target.bottom, target.width, target.height)
            drawQuad(pictureCoords)
            drawCorners(target)
            drawLabel(target)
            if (!EGL14.eglSwapBuffers(display, window)) {
                AppLog.w("ClusterBlit: the tile's surface is gone (EGL error 0x${Integer.toHexString(EGL14.eglGetError())})")
                detachWindow()
                return
            }
            if (!shownOnWindow) {
                shownOnWindow = true
                onShown()
            }
        } catch (e: Exception) {
            AppLog.w("ClusterBlit: draw failed (${e.message})")
        }
    }

    private fun drawQuad(coords: FloatBuffer) {
        GLES20.glUseProgram(program)
        GLES20.glEnableVertexAttribArray(positionLocation)
        GLES20.glVertexAttribPointer(positionLocation, 2, GLES20.GL_FLOAT, false, 0, quadVertices)
        GLES20.glEnableVertexAttribArray(coordLocation)
        GLES20.glVertexAttribPointer(coordLocation, 2, GLES20.GL_FLOAT, false, 0, coords)
        GLES20.glUniformMatrix4fv(matrixLocation, 1, false, matrix, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    /**
     * Test: the last decoded frame, whole (margins included), saved as a PNG, to see what the phone
     * drew and where. [done] is told on this object's thread.
     */
    fun grab(file: File, done: (Boolean) -> Unit) {
        if (released) return done(false)
        handler.post { done(hasFrame && saveFrame(file)) }
    }

    private fun saveFrame(file: File): Boolean {
        val buffers = IntArray(1)
        val textures = IntArray(1)
        return try {
            GLES20.glGenFramebuffers(1, buffers, 0)
            GLES20.glGenTextures(1, textures, 0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textures[0])
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, codecWidth, codecHeight, 0,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, buffers[0])
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, textures[0], 0)
            check(GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) == GLES20.GL_FRAMEBUFFER_COMPLETE) { "framebuffer" }
            GLES20.glViewport(0, 0, codecWidth, codecHeight)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
            filter(GLES20.GL_NEAREST)
            drawQuad(frameCoords)
            val pixels = ByteBuffer.allocateDirect(codecWidth * codecHeight * 4).order(ByteOrder.nativeOrder())
            GLES20.glReadPixels(0, 0, codecWidth, codecHeight, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixels)
            // GL rows start at the bottom: flip them into the bitmap.
            val row = ByteArray(codecWidth * 4)
            val flipped = ByteBuffer.allocate(codecWidth * codecHeight * 4)
            for (y in codecHeight - 1 downTo 0) {
                pixels.position(y * codecWidth * 4)
                pixels.get(row)
                flipped.put(row)
            }
            flipped.rewind()
            val bitmap = Bitmap.createBitmap(codecWidth, codecHeight, Bitmap.Config.ARGB_8888)
            bitmap.copyPixelsFromBuffer(flipped)
            file.parentFile?.mkdirs()
            file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
            true
        } catch (e: Exception) {
            AppLog.w("ClusterBlit: grab failed (${e.message})")
            false
        } finally {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            GLES20.glDeleteFramebuffers(1, buffers, 0)
            GLES20.glDeleteTextures(1, textures, 0)
            // The tile's filter is set again at its next draw.
            scaled = null
        }
    }

    /** Stops drawing and frees EGL; synchronous, so the tile's surface may go once it returns. */
    fun release() {
        released = true
        val done = CountDownLatch(1)
        handler.post { tearDown(); done.countDown() }
        done.await(1, TimeUnit.SECONDS)
        thread.quitSafely()
    }

    private fun tearDown() {
        runCatching { input?.release() }
        runCatching { texture?.release() }
        input = null
        texture = null
        hasFrame = false
        if (display != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (window != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, window)
            if (offscreen != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, offscreen)
            if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
            EGL14.eglTerminate(display)
        }
        display = EGL14.EGL_NO_DISPLAY
        window = EGL14.EGL_NO_SURFACE
        offscreen = EGL14.EGL_NO_SURFACE
        context = EGL14.EGL_NO_CONTEXT
    }

    /**
     * A program of two shaders, or 0 when the car's driver refuses one: its reason goes to the log,
     * which is the only place a refused shader shows (it draws nothing and raises nothing).
     */
    private fun program(name: String, vertex: String, fragment: String): Int {
        val status = IntArray(1)
        fun shader(type: Int, source: String): Int {
            val id = GLES20.glCreateShader(type)
            GLES20.glShaderSource(id, source)
            GLES20.glCompileShader(id)
            GLES20.glGetShaderiv(id, GLES20.GL_COMPILE_STATUS, status, 0)
            if (status[0] != 0) return id
            val kind = if (type == GLES20.GL_VERTEX_SHADER) "vertex" else "fragment"
            AppLog.e("ClusterBlit: the driver refuses the $name $kind shader: ${GLES20.glGetShaderInfoLog(id).trim()}")
            GLES20.glDeleteShader(id)
            return 0
        }
        val vertexShader = shader(GLES20.GL_VERTEX_SHADER, vertex)
        val fragmentShader = shader(GLES20.GL_FRAGMENT_SHADER, fragment)
        if (vertexShader == 0 || fragmentShader == 0) return 0
        val id = GLES20.glCreateProgram()
        GLES20.glAttachShader(id, vertexShader)
        GLES20.glAttachShader(id, fragmentShader)
        GLES20.glLinkProgram(id)
        GLES20.glGetProgramiv(id, GLES20.GL_LINK_STATUS, status, 0)
        if (status[0] != 0) return id
        AppLog.e("ClusterBlit: the driver refuses the $name program: ${GLES20.glGetProgramInfoLog(id).trim()}")
        GLES20.glDeleteProgram(id)
        return 0
    }

    private companion object {
        /** Detach is called on the lending app's main thread: it must not wait long. */
        const val DETACH_WAIT_MS = 250L
        const val LABEL_TICK_MS = 1_000L
        val QUAD = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
        val FULL = floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)
        /** A bitmap's first row is the top of the picture: flipped for GL's bottom-up quad. */
        val FLIPPED = floatArrayOf(0f, 1f, 1f, 1f, 0f, 0f, 1f, 0f)
        fun floats(values: FloatArray): FloatBuffer = ByteBuffer.allocateDirect(values.size * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(values); position(0) }
    }
}

/**
 * The copy's shaders, in GLSL ES 1.00, apart from the class so a test can read them: nothing on the
 * build machine compiles them, only the car's driver does, and a shader it refuses draws nothing.
 */
internal object ClusterShaders {
    const val LABEL_VERTEX = """
        attribute vec4 aPosition;
        attribute vec2 aTexCoord;
        varying vec2 vTexCoord;
        void main() {
            gl_Position = aPosition;
            vTexCoord = aTexCoord;
        }"""
    const val CORNER_VERTEX = """
        attribute vec4 aPosition;
        void main() { gl_Position = aPosition; }"""
    /**
     * Black outside the rounded rectangle [uRect] (left, bottom, width, height in pixels), from
     * its signed distance: a one-pixel soft edge, or a fade over [uFade] pixels inside
     * it, eased at both ends so that it shows no line (#116).
     * (2.2.8-beta19 to beta22 named the half size "half", a word GLSL ES reserves: the cars'
     * driver refused the shader, and neither the corners nor the fade were drawn.)
     */
    const val CORNER_FRAGMENT = """
        precision mediump float;
        uniform vec4 uRect;
        uniform float uRadius;
        uniform float uFade;
        void main() {
            vec2 halfSize = uRect.zw * 0.5;
            vec2 q = abs(gl_FragCoord.xy - uRect.xy - halfSize) - (halfSize - vec2(uRadius));
            float dist = length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - uRadius;
            float alpha = uFade > 0.0 ? clamp((dist + uFade) / uFade, 0.0, 1.0) : clamp(dist + 0.5, 0.0, 1.0);
            if (uFade > 0.0) alpha = alpha * alpha * (3.0 - 2.0 * alpha);
            if (alpha <= 0.0) discard;
            gl_FragColor = vec4(0.0, 0.0, 0.0, alpha);
        }"""
    const val LABEL_FRAGMENT = """
        precision mediump float;
        varying vec2 vTexCoord;
        uniform sampler2D sTexture;
        void main() { gl_FragColor = texture2D(sTexture, vTexCoord); }"""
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

    /** Every source, by name, for the checks. */
    val ALL = mapOf(
        "LABEL_VERTEX" to LABEL_VERTEX, "LABEL_FRAGMENT" to LABEL_FRAGMENT,
        "CORNER_VERTEX" to CORNER_VERTEX, "CORNER_FRAGMENT" to CORNER_FRAGMENT,
        "VERTEX" to VERTEX, "FRAGMENT" to FRAGMENT,
    )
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
