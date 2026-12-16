package com.depthware.lwp.diffuse.service

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.os.BadParcelableException
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import android.view.Surface
import androidx.core.os.BundleCompat
import androidx.lifecycle.Observer
import com.depthware.lwp.diffuse.engine.PlayerArtwork
import com.depthware.lwp.diffuse.manager.GdxPlayerManager
import com.depthware.lwp.diffuse.manager.ViewModelManager
import java.util.UUID

// Public V1 connection: START includes the sink Surface, width/height in arg1/2,
// and a replyTo Messenger. READY means a frame was submitted. Unbind ends output.
internal object FlickWallpaperProtocol {
    const val ACTION = "com.depthware.lwp.diffuse.action.FLICK_WALLPAPER_V1"
    const val START = 1
    const val STOP = 2
    const val READY = 3
    const val FAILED = 4
    const val UPDATE = 5 // Private to the render process.
    const val SURFACE = "surface"
    const val SESSION = "session"
    const val ARTWORK = "artwork"
    const val ARTWORK_CHANGED = "artworkChanged"
    const val MAX_DIMENSION = 1080

    /** The music players this output is for; anyone else is not answered. */
    val CLIENTS = setOf(
        "com.mossapps.flick",
        "app.shift.player",
        "app.shift.player.preview"
    )
}

class FlickWallpaperService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private val endpoint = Messenger(Handler(Looper.getMainLooper(), ::handleMessage))
    private var session: StreamSession? = null

    override fun onBind(intent: Intent): IBinder? =
        endpoint.binder.takeIf { intent.action == FlickWallpaperProtocol.ACTION }

    override fun onUnbind(intent: Intent): Boolean {
        stop()
        return false
    }

    override fun onDestroy() {
        stop()
        super.onDestroy()
    }

    private fun handleMessage(message: Message): Boolean {
        val packages = packageManager.getPackagesForUid(message.sendingUid)
        if (packages?.any { it in FlickWallpaperProtocol.CLIENTS } != true) return true
        val client = message.replyTo ?: return true
        when (message.what) {
            FlickWallpaperProtocol.START -> start(client, message)
            FlickWallpaperProtocol.STOP -> if (session?.client?.binder == client.binder) stop()
        }
        return true
    }

    private fun start(client: Messenger, message: Message) {
        val surface = try {
            BundleCompat.getParcelable(
                message.data, FlickWallpaperProtocol.SURFACE, Surface::class.java
            )
        } catch (_: BadParcelableException) {
            null
        }
        val width = message.arg1
        val height = message.arg2
        val range = 1..FlickWallpaperProtocol.MAX_DIMENSION
        if (surface?.isValid != true || width !in range || height !in range) {
            surface?.release()
            reply(client, FlickWallpaperProtocol.FAILED)
            return
        }

        stop()
        val stream = StreamSession(client, surface, width, height)
        session = stream
        if (!stream.open()) fail(stream)
    }

    private fun stop() {
        val stream = session ?: return
        session = null
        stream.close()
    }

    private fun fail(stream: StreamSession) {
        if (session !== stream) return
        stop()
        reply(stream.client, FlickWallpaperProtocol.FAILED)
    }

    private fun reply(client: Messenger, status: Int) {
        try {
            client.send(Message.obtain(null, status))
        } catch (_: RemoteException) {
            if (session?.client?.binder == client.binder) stop()
        }
    }

    private inner class StreamSession(
        val client: Messenger,
        surface: Surface,
        private val width: Int,
        private val height: Int
    ) : ServiceConnection {
        private val id = UUID.randomUUID().toString()
        private var pendingSurface: Surface? = surface
        private var bindingRequested = false
        private var watchingClient = false
        private var renderer: Messenger? = null
        private var lastArtwork: Bitmap? = null
        private val clientDeath = IBinder.DeathRecipient {
            handler.post { if (session === this) stop() }
        }
        private val renderReply = Messenger(Handler(Looper.getMainLooper()) { message ->
            if (session === this) {
                when (message.what) {
                    FlickWallpaperProtocol.READY -> reply(client, FlickWallpaperProtocol.READY)
                    FlickWallpaperProtocol.FAILED -> fail(this)
                }
            }
            true
        })

        private val model = ViewModelManager.viewModel
        private val beat = GdxPlayerManager.beatForWallpaperOutput
        private val sources = listOf(
            model.playerTexture, model.isPlaying, model.noiseScale, model.noiseSpeedMin,
            model.noiseSpeedMax, model.postProcessingEffectMode, model.enablePerformanceMode,
            model.liveBeatsStrength, model.brightnessOffsetToApply, model.saturation,
            model.hdrEnabledToApply, model.hdrIntensity, beat
        )
        private val sendUpdate = Runnable {
            if (session === this) send(FlickWallpaperProtocol.UPDATE)
        }
        private val changed = Observer<Any?> {
            handler.removeCallbacks(sendUpdate)
            handler.post(sendUpdate)
        }

        fun open(): Boolean = try {
            client.binder.linkToDeath(clientDeath, 0)
            watchingClient = true
            bindingRequested = true
            bindService(
                Intent(this@FlickWallpaperService, FlickWallpaperRenderService::class.java),
                this,
                Context.BIND_AUTO_CREATE
            )
        } catch (_: RemoteException) {
            false
        } catch (_: RuntimeException) {
            false
        }

        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            if (session !== this) return
            renderer = Messenger(binder)
            sources.forEach { it.observeForever(changed) }
            handler.removeCallbacks(sendUpdate)
            send(FlickWallpaperProtocol.START)
        }

        override fun onServiceDisconnected(name: ComponentName) = fail(this)
        override fun onBindingDied(name: ComponentName) = fail(this)
        override fun onNullBinding(name: ComponentName) = fail(this)

        private fun send(what: Int) {
            val endpoint = renderer ?: return
            val surface = pendingSurface
            try {
                endpoint.send(Message.obtain(null, what, width, height).apply {
                    replyTo = renderReply
                    data = state().apply {
                        putString(FlickWallpaperProtocol.SESSION, id)
                        if (surface != null) putParcelable(FlickWallpaperProtocol.SURFACE, surface)
                    }
                })
            } catch (_: RemoteException) {
                fail(this)
            } catch (_: RuntimeException) {
                fail(this)
            } finally {
                pendingSurface?.release()
                pendingSurface = null
            }
        }

        private fun state() = Bundle().apply {
            putBoolean("playing", model.isPlaying.value ?: false)
            putFloat("noiseScale", model.noiseScale.value ?: 0.8f)
            putFloat("speedMin", model.noiseSpeedMin.value ?: 0.08f)
            putFloat("speedMax", model.noiseSpeedMax.value ?: 0.5f)
            putString("effect", model.postProcessingEffectMode.value ?: "blur")
            putBoolean("performanceMode", model.enablePerformanceMode.value ?: false)
            putFloat("beatStrength", model.liveBeatsStrength.value ?: 1.0f)
            putFloat("brightness", model.brightnessOffsetToApply.value ?: 0.0f)
            putFloat("saturation", model.saturation.value ?: 1.0f)
            putBoolean("hdr", model.hdrEnabledToApply.value ?: false)
            putFloat("hdrIntensity", model.hdrIntensity.value ?: 1.6f)
            beat.value?.let { (bpm, confidence) ->
                putFloat("bpm", bpm)
                putFloat("beatConfidence", confidence)
            }
            val artwork = model.playerTexture.value?.takeUnless { it.isRecycled }
            if (artwork !== lastArtwork) {
                val prepared = artwork?.let { PlayerArtwork.prepare(this@FlickWallpaperService, it) }
                val bitmap = if (Build.VERSION.SDK_INT >= 26 && prepared?.config == Bitmap.Config.HARDWARE) {
                    prepared.copy(Bitmap.Config.ARGB_8888, false)
                } else {
                    prepared
                }
                putBoolean(FlickWallpaperProtocol.ARTWORK_CHANGED, true)
                putParcelable(FlickWallpaperProtocol.ARTWORK, bitmap)
                lastArtwork = artwork
            }
        }

        fun close() {
            handler.removeCallbacks(sendUpdate)
            sources.forEach { it.removeObserver(changed) }
            try {
                renderer?.send(Message.obtain(null, FlickWallpaperProtocol.STOP).apply {
                    data = Bundle().apply { putString(FlickWallpaperProtocol.SESSION, id) }
                })
            } catch (_: RemoteException) {
                // The renderer's process has already gone away.
            }
            renderer = null
            if (bindingRequested) {
                try {
                    unbindService(this)
                } catch (_: IllegalArgumentException) {
                    // Android did not register this connection.
                }
            }
            if (watchingClient) client.binder.unlinkToDeath(clientDeath, 0)
            pendingSurface?.release()
            pendingSurface = null
        }
    }
}
