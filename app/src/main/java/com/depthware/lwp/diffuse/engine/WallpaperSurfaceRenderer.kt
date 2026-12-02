package com.depthware.lwp.diffuse.engine

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES20
import android.os.Build
import android.os.Bundle
import android.os.Debug
import android.os.Handler
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.Log
import android.view.Surface
import androidx.core.os.BundleCompat
import com.badlogic.gdx.AbstractGraphics
import com.badlogic.gdx.Application
import com.badlogic.gdx.ApplicationLogger
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.Graphics
import com.badlogic.gdx.LifecycleListener
import com.badlogic.gdx.backends.android.AndroidApplicationLogger
import com.badlogic.gdx.backends.android.AndroidGL20
import com.badlogic.gdx.backends.android.DefaultAndroidFiles
import com.badlogic.gdx.graphics.Cursor
import com.badlogic.gdx.graphics.GL20
import com.badlogic.gdx.graphics.Mesh
import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.graphics.Texture
import com.badlogic.gdx.graphics.glutils.FrameBuffer
import com.badlogic.gdx.graphics.glutils.GLVersion
import com.badlogic.gdx.graphics.glutils.ShaderProgram
import com.badlogic.gdx.utils.GdxNativesLoader
import com.depthware.lwp.diffuse.service.FlickWallpaperProtocol

/** Hosts the same player as the wallpaper, with an EGL window supplied by a texture consumer. */
internal class WallpaperSurfaceRenderer(
    private val context: Context,
    private val worker: Handler,
    private val output: Surface,
    private val width: Int,
    private val height: Int,
    private val report: (ready: Boolean) -> Unit
) {
    private var display = EGL14.EGL_NO_DISPLAY
    private var eglContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface = EGL14.EGL_NO_SURFACE
    private val player = DiffusePlayer()
    private var application: SurfaceApplication? = null
    private var playerCreated = false
    private var closed = false
    private var playing = false
    private var firstFrame = true
    private var artworkLoaded = false
    private var frameScheduled = false
    private var nextFrameAt = 0L
    private var lastFrameAt = 0L
    private val emptyBands = DoubleArray(0)
    private val render = Runnable {
        frameScheduled = false
        withRenderer {
            val now = SystemClock.uptimeMillis()
            val graphics = checkNotNull(application).surfaceGraphics
            graphics.secondsSinceFrame = if (playing && lastFrameAt != 0L) {
                (now - lastFrameAt).coerceAtMost(100L) / 1000.0f
            } else {
                0.0f
            }
            lastFrameAt = now
            nextFrameAt = now + 34L // At most 30 frames per second.
            graphics.renderedFrames++
            player.render()
            requireEgl(EGL14.eglSwapBuffers(display, eglSurface), "eglSwapBuffers")
            if (firstFrame) {
                firstFrame = false
                report(true)
            }
            if (playing) requestFrame()
        }
    }

    fun start(state: Bundle) = withRenderer {
        makeContextCurrent()
        GdxNativesLoader.load()
        val graphics = SurfaceGraphics(width, height, context.resources.displayMetrics)
        application = SurfaceApplication(context, player, graphics, worker).also { it.install() }
        player.create()
        playerCreated = true
        player.resize(width, height)
        applyState(state)
    }

    fun update(state: Bundle) = withRenderer { applyState(state) }

    private fun applyState(state: Bundle) {
        val newPlaying = state.getBoolean("playing")
        if (playing != newPlaying) lastFrameAt = 0L
        playing = newPlaying
        player.setPlaybackState(0L, playing)
        player.setSpeedRange(state.getFloat("speedMin"), state.getFloat("speedMax"))
        player.setNoiseScale(state.getFloat("noiseScale"))
        player.setPostProcessingMode(state.getString("effect", "blur"))
        player.setPerformanceMode(state.getBoolean("performanceMode"))
        player.setAudioStrength(state.getFloat("beatStrength"))
        player.setAudio(emptyBands, state.getFloat("bpm"), state.getFloat("beatConfidence"))
        player.setBrightnessFilter(state.getFloat("brightness"))
        player.setSaturation(state.getFloat("saturation"))
        player.setHdrConfig(state.getBoolean("hdr"), state.getFloat("hdrIntensity"))
        if (!artworkLoaded || state.getBoolean(FlickWallpaperProtocol.ARTWORK_CHANGED)) {
            val supplied = BundleCompat.getParcelable(
                state, FlickWallpaperProtocol.ARTWORK, Bitmap::class.java
            )
            val artwork = supplied ?: PlayerArtwork.prepare(context, null)
            PlayerArtwork.upload(player, artwork, immediate = firstFrame || !playing)
            artworkLoaded = true
        }
        requestFrame()
    }

    private fun requestFrame() {
        if (closed || frameScheduled) return
        frameScheduled = true
        worker.postAtTime(render, maxOf(nextFrameAt, SystemClock.uptimeMillis()))
    }

    private fun withRenderer(work: () -> Unit) {
        if (closed) return
        try {
            work()
        } catch (e: RuntimeException) {
            Log.w("DiffuseWallpaperOutput", "Could not render to Flick", e)
            close()
            report(false)
        }
    }

    private fun makeContextCurrent() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        requireEgl(display != EGL14.EGL_NO_DISPLAY, "eglGetDisplay")
        requireEgl(EGL14.eglInitialize(display, IntArray(1), 0, IntArray(1), 0), "eglInitialize")
        val attributes = intArrayOf(
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val found = IntArray(1)
        requireEgl(EGL14.eglChooseConfig(display, attributes, 0, configs, 0, 1, found, 0), "eglChooseConfig")
        val config = checkNotNull(configs[0]) { "No ES2 configuration for the wallpaper surface" }
        eglContext = EGL14.eglCreateContext(
            display, config, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0
        )
        requireEgl(eglContext != EGL14.EGL_NO_CONTEXT, "eglCreateContext")
        eglSurface = EGL14.eglCreateWindowSurface(display, config, output, intArrayOf(EGL14.EGL_NONE), 0)
        requireEgl(eglSurface != EGL14.EGL_NO_SURFACE, "eglCreateWindowSurface")
        requireEgl(EGL14.eglMakeCurrent(display, eglSurface, eglSurface, eglContext), "eglMakeCurrent")
    }

    private fun requireEgl(success: Boolean, operation: String) {
        check(success) { "$operation failed (EGL error 0x${EGL14.eglGetError().toString(16)})" }
    }

    fun close() {
        if (closed) return
        closed = true
        worker.removeCallbacks(render)
        application?.let {
            if (playerCreated) runCatching { player.dispose() }
            it.uninstall()
        }
        application = null
        if (display != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, eglSurface)
            if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, eglContext)
            EGL14.eglTerminate(display)
            EGL14.eglReleaseThread()
        }
        output.release()
    }
}

// Only the libGDX services used by DiffusePlayer are available on this surface.
private class SurfaceApplication(
    context: Context,
    private val player: DiffusePlayer,
    val surfaceGraphics: SurfaceGraphics,
    private val worker: Handler
) : Application {
    private val assetFiles = DefaultAndroidFiles(context.assets, ContextWrapper(context), true)
    private var logger: ApplicationLogger = AndroidApplicationLogger()
    private var loggingLevel = Application.LOG_INFO

    fun install() {
        Gdx.app = this
        Gdx.files = assetFiles
        Gdx.graphics = surfaceGraphics
        Gdx.gl = surfaceGraphics.getGL20()
        Gdx.gl20 = Gdx.gl
    }

    fun uninstall() {
        Mesh.clearAllMeshes(this)
        Texture.clearAllTextures(this)
        ShaderProgram.clearAllShaderPrograms(this)
        FrameBuffer.clearAllFrameBuffers(this)
        Gdx.gl = null
        Gdx.gl20 = null
        Gdx.graphics = null
        Gdx.files = null
        Gdx.app = null
    }

    override fun getApplicationListener() = player
    override fun getGraphics() = surfaceGraphics
    override fun getAudio() = null
    override fun getInput() = null
    override fun getFiles() = assetFiles
    override fun getNet() = null

    override fun log(tag: String, message: String) {
        if (loggingLevel >= Application.LOG_INFO) logger.log(tag, message)
    }

    override fun log(tag: String, message: String, exception: Throwable) {
        if (loggingLevel >= Application.LOG_INFO) logger.log(tag, message, exception)
    }

    override fun error(tag: String, message: String) {
        if (loggingLevel >= Application.LOG_ERROR) logger.error(tag, message)
    }

    override fun error(tag: String, message: String, exception: Throwable) {
        if (loggingLevel >= Application.LOG_ERROR) logger.error(tag, message, exception)
    }

    override fun debug(tag: String, message: String) {
        if (loggingLevel >= Application.LOG_DEBUG) logger.debug(tag, message)
    }

    override fun debug(tag: String, message: String, exception: Throwable) {
        if (loggingLevel >= Application.LOG_DEBUG) logger.debug(tag, message, exception)
    }

    override fun setLogLevel(logLevel: Int) { loggingLevel = logLevel }
    override fun getLogLevel() = loggingLevel
    override fun setApplicationLogger(applicationLogger: ApplicationLogger) { logger = applicationLogger }
    override fun getApplicationLogger() = logger
    override fun getType() = Application.ApplicationType.Android
    override fun getVersion() = Build.VERSION.SDK_INT
    override fun getJavaHeap() = Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() }
    override fun getNativeHeap() = Debug.getNativeHeapAllocatedSize()
    override fun getPreferences(name: String) = error("Preferences are owned by the main process")
    override fun getClipboard() = null
    override fun postRunnable(runnable: Runnable) { worker.post { if (Gdx.app === this) runnable.run() } }
    override fun exit() = Unit
    override fun addLifecycleListener(listener: LifecycleListener) = Unit
    override fun removeLifecycleListener(listener: LifecycleListener) = Unit
}

private class SurfaceGraphics(
    private val pixelWidth: Int,
    private val pixelHeight: Int,
    private val metrics: DisplayMetrics
) : AbstractGraphics() {
    private var gl: GL20 = AndroidGL20()
    var secondsSinceFrame = 0.0f
    var renderedFrames = 0L
    private var continuous = true
    private val extensions = GLES20.glGetString(GLES20.GL_EXTENSIONS).orEmpty().split(' ').toSet()
    private val version = GLVersion(
        Application.ApplicationType.Android,
        GLES20.glGetString(GLES20.GL_VERSION),
        GLES20.glGetString(GLES20.GL_VENDOR),
        GLES20.glGetString(GLES20.GL_RENDERER)
    )

    override fun isGL30Available() = false
    override fun isGL31Available() = false
    override fun isGL32Available() = false
    override fun getGL20() = gl
    override fun getGL30() = null
    override fun getGL31() = null
    override fun getGL32() = null
    override fun setGL20(gl20: GL20) {
        gl = gl20
        Gdx.gl = gl20
        Gdx.gl20 = gl20
    }
    override fun setGL30(gl30: com.badlogic.gdx.graphics.GL30?) = Unit
    override fun setGL31(gl31: com.badlogic.gdx.graphics.GL31?) = Unit
    override fun setGL32(gl32: com.badlogic.gdx.graphics.GL32?) = Unit
    override fun getWidth() = pixelWidth
    override fun getHeight() = pixelHeight
    override fun getBackBufferWidth() = pixelWidth
    override fun getBackBufferHeight() = pixelHeight
    override fun getSafeInsetLeft() = 0
    override fun getSafeInsetTop() = 0
    override fun getSafeInsetBottom() = 0
    override fun getSafeInsetRight() = 0
    override fun getFrameId() = renderedFrames
    override fun getDeltaTime() = secondsSinceFrame
    override fun getFramesPerSecond() = if (secondsSinceFrame > 0f) (1f / secondsSinceFrame).toInt() else 0
    override fun getType() = Graphics.GraphicsType.AndroidGL
    override fun getGLVersion() = version
    override fun getPpiX() = metrics.xdpi
    override fun getPpiY() = metrics.ydpi
    override fun getPpcX() = ppiX / 2.54f
    override fun getPpcY() = ppiY / 2.54f
    override fun getDensity() = metrics.density
    override fun supportsDisplayModeChange() = false
    override fun getPrimaryMonitor() = null
    override fun getMonitor() = null
    override fun getMonitors() = emptyArray<Graphics.Monitor>()
    override fun getDisplayModes() = emptyArray<Graphics.DisplayMode>()
    override fun getDisplayModes(monitor: Graphics.Monitor) = getDisplayModes()
    override fun getDisplayMode() = null
    override fun getDisplayMode(monitor: Graphics.Monitor) = null
    override fun setFullscreenMode(displayMode: Graphics.DisplayMode) = false
    override fun setWindowedMode(width: Int, height: Int) = false
    override fun setTitle(title: String) = Unit
    override fun setUndecorated(undecorated: Boolean) = Unit
    override fun setResizable(resizable: Boolean) = Unit
    override fun setVSync(vsync: Boolean) = Unit
    override fun setForegroundFPS(fps: Int) = Unit
    override fun getBufferFormat() = Graphics.BufferFormat(8, 8, 8, 8, 0, 0, 0, false)
    override fun supportsExtension(extension: String) = extension in extensions
    override fun setContinuousRendering(isContinuous: Boolean) { continuous = isContinuous }
    override fun isContinuousRendering() = continuous
    override fun requestRendering() = Unit
    override fun isFullscreen() = false
    override fun newCursor(pixmap: Pixmap, xHotspot: Int, yHotspot: Int) = null
    override fun setCursor(cursor: Cursor) = Unit
    override fun setSystemCursor(systemCursor: Cursor.SystemCursor) = Unit
}
