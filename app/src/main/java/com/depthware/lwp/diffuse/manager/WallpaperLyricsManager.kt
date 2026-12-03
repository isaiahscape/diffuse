package com.depthware.lwp.diffuse.manager

import com.depthware.lwp.diffuse.engine.WallpaperLyricsStyle
import com.depthware.lwp.diffuse.ui.lyrics.LyricsLine
import com.depthware.lwp.diffuse.util.DiffuseUtils
import com.depthware.lwp.diffuse.util.LyricsProvider
import com.depthware.lwp.diffuse.util.LyricsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Fetches synced lyrics for the playing track and keeps the wallpaper's lyrics overlay
 * in step with playback. Lives in the main process alongside [GdxPlayerManager].
 */
object WallpaperLyricsManager {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var fetchJob: Job? = null
    private var activeTrackKey = ""

    private var lines: List<LyricsLine> = emptyList()
    private var style = WallpaperLyricsStyle()

    fun init() {
        val vm = ViewModelManager.viewModel

        val onTrackChanged = { refreshTrack() }
        vm.playingTitle.observeForever { onTrackChanged() }
        vm.playingText.observeForever { onTrackChanged() }
        vm.playingSubText.observeForever { onTrackChanged() }
        vm.playingDurationMs.observeForever { onTrackChanged() }
        vm.lyricsProvider.observeForever { onTrackChanged() }

        val onPlayback = { pushPlayback() }
        vm.playingProgress.observeForever { onPlayback() }
        vm.playingPositionUpdateTimeMs.observeForever { onPlayback() }
        vm.playingPlaybackSpeed.observeForever { onPlayback() }
        vm.isPlaying.observeForever { onPlayback() }
    }

    /** Re-sends everything after the GL player (re)starts. */
    fun onPlayerReady() {
        GdxPlayerManager.setLyricsStyle(style)
        GdxPlayerManager.setLyrics(lines)
        pushPlayback()
    }

    fun setStyle(newStyle: WallpaperLyricsStyle) {
        val wasEnabled = style.enabled
        style = newStyle
        GdxPlayerManager.setLyricsStyle(newStyle)
        if (newStyle.enabled != wasEnabled) {
            activeTrackKey = ""
            refreshTrack()
        }
    }

    private fun refreshTrack() {
        val vm = ViewModelManager.viewModel
        val title = vm.playingTitle.value.orEmpty()
        val artist = vm.playingText.value.orEmpty()
        val album = vm.playingSubText.value.orEmpty()
        val durationMs = vm.playingDurationMs.value ?: 0L
        val provider = LyricsProvider.fromKey(vm.lyricsProvider.value)

        val key = if (style.enabled) "${provider.key}|$artist|$title|$album" else ""
        if (key == activeTrackKey) return
        activeTrackKey = key

        fetchJob?.cancel()
        publishLines(emptyList())
        if (!style.enabled || title.isBlank()) return

        fetchJob = scope.launch {
            val result = withContext(Dispatchers.IO) {
                try {
                    LyricsRepository.fetchLyrics(title, artist, album, durationMs, provider)
                } catch (e: Exception) {
                    DiffuseUtils.logError(e, report = false)
                    null
                }
            }
            if (activeTrackKey != key) return@launch
            // Unsynced lyrics can't follow playback, so the wallpaper only shows synced ones.
            if (result != null && result.isSynced) {
                publishLines(result.lyrics.lyrics)
            }
        }
    }

    private fun publishLines(newLines: List<LyricsLine>) {
        lines = newLines
        GdxPlayerManager.setLyrics(newLines)
    }

    private fun pushPlayback() {
        val vm = ViewModelManager.viewModel
        GdxPlayerManager.setLyricsPlayback(
            positionMs = vm.playingProgress.value ?: 0L,
            updateRealtimeMs = vm.playingPositionUpdateTimeMs.value ?: 0L,
            speed = vm.playingPlaybackSpeed.value ?: 1f,
            playing = vm.isPlaying.value == true
        )
    }
}
