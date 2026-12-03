package com.depthware.lwp.diffuse.manager

import android.graphics.Bitmap
import android.graphics.Color
import androidx.lifecycle.MutableLiveData
import com.depthware.lwp.diffuse.application.DiffuseApplication
import com.depthware.lwp.diffuse.engine.WallpaperLyricsStyle
import com.depthware.lwp.diffuse.ui.lyrics.LyricsLine
import com.depthware.lwp.diffuse.util.DiffuseUtils
import com.depthware.lwp.diffuse.util.LyricsProvider
import com.depthware.lwp.diffuse.util.LyricsRepository
import com.depthware.lwp.diffuse.v2.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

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
    private var paletteColor = Color.WHITE

    /** What the wallpaper is showing for the current track, for the settings card. */
    val status = MutableLiveData("")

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

        vm.playerTexture.observeForever { bitmap ->
            paletteColor = bitmap?.let { lightPaletteColor(it) } ?: Color.WHITE
            if (vm.wallpaperLyricsMatchPalette.value == true) updateStyleFromSettings()
        }
        listOf(
            vm.wallpaperLyricsEnabled,
            vm.wallpaperLyricsSize,
            vm.wallpaperLyricsPosition,
            vm.wallpaperLyricsOpacity,
            vm.wallpaperLyricsContextLines,
            vm.wallpaperLyricsAlignment,
            vm.wallpaperLyricsMatchPalette,
            vm.wallpaperLyricsWordSweep,
            vm.wallpaperLyricsShadow,
            vm.wallpaperLyricsWeight,
            vm.wallpaperLyricsGlow,
            vm.wallpaperLyricsOffsetMs,
            vm.wallpaperLyricsHideWhenPaused
        ).forEach { field -> field.observeForever { updateStyleFromSettings() } }
    }

    private fun updateStyleFromSettings() {
        val vm = ViewModelManager.viewModel
        val newStyle = WallpaperLyricsStyle(
            enabled = vm.wallpaperLyricsEnabled.value ?: false,
            textSizeSp = vm.wallpaperLyricsSize.value ?: 24f,
            color = if (vm.wallpaperLyricsMatchPalette.value == true) paletteColor else Color.WHITE,
            opacity = vm.wallpaperLyricsOpacity.value ?: 1f,
            verticalPosition = vm.wallpaperLyricsPosition.value ?: 0.5f,
            alignment = WallpaperLyricsStyle.Alignment.fromKey(vm.wallpaperLyricsAlignment.value),
            contextLines = vm.wallpaperLyricsContextLines.value ?: 1,
            wordSweep = vm.wallpaperLyricsWordSweep.value ?: true,
            shadow = vm.wallpaperLyricsShadow.value ?: true,
            weight = WallpaperLyricsStyle.FontWeight.fromKey(vm.wallpaperLyricsWeight.value),
            glow = vm.wallpaperLyricsGlow.value ?: 0.6f,
            offsetMs = (vm.wallpaperLyricsOffsetMs.value ?: 0f).toInt(),
            hideWhenPaused = vm.wallpaperLyricsHideWhenPaused.value ?: false
        )
        if (newStyle != style) setStyle(newStyle)
    }

    /**
     * Picks the album art's dominant vivid hue and turns it into a light tint, so text
     * follows the artwork while staying readable over the blurred wallpaper.
     */
    private fun lightPaletteColor(source: Bitmap): Int {
        if (source.isRecycled || source.width <= 0 || source.height <= 0) return Color.WHITE
        val sample = try {
            Bitmap.createScaledBitmap(source, 24, 24, true)
        } catch (_: Exception) {
            return Color.WHITE
        }
        val pixels = IntArray(sample.width * sample.height)
        sample.getPixels(pixels, 0, sample.width, 0, 0, sample.width, sample.height)
        if (sample !== source) sample.recycle()

        val hsv = FloatArray(3)
        var sumX = 0.0
        var sumY = 0.0
        var sumSat = 0.0
        var totalWeight = 0.0
        for (pixel in pixels) {
            Color.colorToHSV(pixel, hsv)
            if (hsv[2] < 0.2f) continue
            val weight = (hsv[1] * hsv[2]).toDouble().let { it * it }
            if (weight <= 0.0) continue
            val angle = Math.toRadians(hsv[0].toDouble())
            sumX += cos(angle) * weight
            sumY += sin(angle) * weight
            sumSat += hsv[1] * weight
            totalWeight += weight
        }
        if (totalWeight < 0.5) return Color.WHITE
        val hue = ((Math.toDegrees(atan2(sumY, sumX)) + 360.0) % 360.0).toFloat()
        val saturation = (sumSat / totalWeight).toFloat()
        return Color.HSVToColor(floatArrayOf(hue, (saturation * 0.5f).coerceIn(0.12f, 0.42f), 1f))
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
        if (!style.enabled) {
            setStatus("")
            return
        }
        if (title.isBlank()) {
            setStatus(string(R.string.status_wallpaper_lyrics_no_song))
            return
        }

        setStatus(string(R.string.status_wallpaper_lyrics_loading))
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
            val found = result?.lyrics?.lyrics.orEmpty()
            val source = result?.provider?.displayName.orEmpty()
            when {
                found.isEmpty() -> setStatus(string(R.string.status_wallpaper_lyrics_none))
                // Unsynced lyrics can't follow playback, so the wallpaper only shows synced ones.
                result?.isSynced != true -> setStatus(string(R.string.status_wallpaper_lyrics_unsynced, source))
                else -> {
                    publishLines(found)
                    val res = if (result?.hasWordTiming == true) {
                        R.string.status_wallpaper_lyrics_word_synced
                    } else {
                        R.string.status_wallpaper_lyrics_synced
                    }
                    setStatus(string(res, found.size, source))
                }
            }
        }
    }

    private fun setStatus(text: String) {
        if (status.value != text) status.value = text
    }

    private fun string(id: Int, vararg args: Any): String =
        DiffuseApplication.appContext().getString(id, *args)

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
