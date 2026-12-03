package com.depthware.lwp.diffuse.application

import android.app.Application
import android.content.Context
import android.os.Build
import com.depthware.lwp.diffuse.manager.AudioVisualizerManager
import com.depthware.lwp.diffuse.manager.GdxPlayerManager
import com.depthware.lwp.diffuse.manager.NotificationChannelManager
import com.depthware.lwp.diffuse.manager.NotificationRegulatorManager
import com.depthware.lwp.diffuse.manager.WallpaperLyricsManager
import com.depthware.lwp.diffuse.service.FlickWallpaperRenderService
import com.depthware.lwp.diffuse.ui.lyrics.AccordUiUtils
import com.google.android.material.color.DynamicColors
import com.orhanobut.logger.AndroidLogAdapter
import com.orhanobut.logger.Logger
import com.orhanobut.logger.PrettyFormatStrategy
import java.io.File

class DiffuseApplication : Application() {

    companion object {
        private lateinit var instance: DiffuseApplication

        fun appContext(): Context = instance
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        // This process only hosts the GL renderer. Media sessions and preferences
        // are owned by the main process and forwarded across the service binding.
        val processName = if (Build.VERSION.SDK_INT >= 28) {
            getProcessName()
        } else {
            runCatching { File("/proc/self/cmdline").readText().substringBefore('\u0000') }.getOrNull()
        }
        if (processName == "$packageName${FlickWallpaperRenderService.PROCESS_SUFFIX}") return

        AccordUiUtils.init(this)
        DynamicColors.applyToActivitiesIfAvailable(this)
        val formatStrategy = PrettyFormatStrategy.newBuilder()
            .tag("Diffuse")
            .methodCount(1)
            .methodOffset(5)
            .build()
        Logger.addLogAdapter(AndroidLogAdapter(formatStrategy))

        GdxPlayerManager.initObservers()
        WallpaperLyricsManager.init()
        AudioVisualizerManager.init()
        NotificationRegulatorManager.schedule()
        NotificationChannelManager.createChannels()
    }
}
