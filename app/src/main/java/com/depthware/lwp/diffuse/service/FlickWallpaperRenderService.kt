package com.depthware.lwp.diffuse.service

import android.app.Service
import android.content.Intent
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.os.RemoteException
import android.view.Surface
import androidx.core.os.BundleCompat
import com.depthware.lwp.diffuse.engine.WallpaperSurfaceRenderer

/** The wallpaper and this renderer have different processes because Gdx uses global GL state. */
class FlickWallpaperRenderService : Service() {
    companion object {
        const val PROCESS_SUFFIX = ":flick_wallpaper"

        // Serialize teardown and setup even when Android recreates the service.
        private val renderThread by lazy {
            HandlerThread("DiffuseWallpaperOutput").apply { start() }
        }
    }

    private val worker by lazy { Handler(renderThread.looper) }
    private val endpoint = Messenger(Handler(Looper.getMainLooper(), ::handleMessage))
    private var destroyed = false
    // Only accessed on the render thread.
    private var active: WallpaperSurfaceRenderer? = null
    private var activeId: String? = null

    override fun onBind(intent: Intent): IBinder = endpoint.binder

    override fun onUnbind(intent: Intent): Boolean {
        worker.post { stop() }
        return false
    }

    override fun onDestroy() {
        destroyed = true
        worker.post { stop() }
        super.onDestroy()
    }

    private fun handleMessage(message: Message): Boolean {
        if (destroyed || message.sendingUid != Process.myUid()) return true
        val data = message.data
        val id = data.getString(FlickWallpaperProtocol.SESSION) ?: return true
        when (message.what) {
            FlickWallpaperProtocol.START -> {
                val client = message.replyTo ?: return true
                val surface = BundleCompat.getParcelable(
                    data, FlickWallpaperProtocol.SURFACE, Surface::class.java
                ) ?: return true
                val width = message.arg1
                val height = message.arg2
                worker.post {
                    stop()
                    val renderer = WallpaperSurfaceRenderer(
                        applicationContext, worker, surface, width, height
                    ) { ready ->
                        try {
                            client.send(Message.obtain(
                                null,
                                if (ready) FlickWallpaperProtocol.READY else FlickWallpaperProtocol.FAILED
                            ))
                        } catch (_: RemoteException) {
                            stop()
                        }
                    }
                    activeId = id
                    active = renderer
                    renderer.start(data)
                }
            }
            FlickWallpaperProtocol.UPDATE -> worker.post {
                if (id == activeId) active?.update(data)
            }
            FlickWallpaperProtocol.STOP -> worker.post {
                if (id == activeId) stop()
            }
        }
        return true
    }

    private fun stop() {
        active?.close()
        active = null
        activeId = null
    }
}
