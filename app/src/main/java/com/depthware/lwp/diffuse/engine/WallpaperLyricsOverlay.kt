package com.depthware.lwp.diffuse.engine

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.opengl.GLES20
import android.opengl.GLUtils
import android.os.SystemClock
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.graphics.GL20
import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.graphics.Texture
import com.badlogic.gdx.graphics.g2d.SpriteBatch
import com.depthware.lwp.diffuse.ui.lyrics.LyricsLine
import com.depthware.lwp.diffuse.ui.lyrics.LyricsWord
import kotlin.math.abs
import kotlin.math.pow

data class WallpaperLyricsStyle(
    val enabled: Boolean = false,
    val textSizeSp: Float = 24f,
    /** ARGB color the white line textures are tinted with. */
    val color: Int = android.graphics.Color.WHITE,
    val opacity: Float = 1f,
    /** Vertical center of the active line, 0 = top of the screen, 1 = bottom. */
    val verticalPosition: Float = 0.5f,
    val alignment: Alignment = Alignment.CENTER,
    /** Number of lines shown before and after the active one. */
    val contextLines: Int = 1,
    val wordSweep: Boolean = true,
    val shadow: Boolean = true,
    val bold: Boolean = true,
    val hideWhenPaused: Boolean = false
) {
    enum class Alignment(val key: String) {
        LEFT("left"),
        CENTER("center"),
        RIGHT("right");

        companion object {
            fun fromKey(key: String?): Alignment = entries.firstOrNull { it.key == key } ?: CENTER
        }
    }
}

/**
 * Draws synced lyrics on top of the wallpaper. Each line is laid out once with Android's
 * text stack (so any script renders) into a white texture; per frame the textures are only
 * tinted, faded, scrolled and clipped for the word-by-word sweep.
 *
 * All methods must be called on the GL thread.
 */
internal class WallpaperLyricsOverlay {

    private class Segment(val left: Float, val right: Float, val startMs: Long, val endMs: Long)

    private class Row(
        val top: Float,
        val bottom: Float,
        val left: Float,
        val right: Float,
        val segments: List<Segment>
    )

    private class LineTexture(
        val texture: Texture,
        val width: Int,
        val height: Int,
        val rows: List<Row>
    )

    private var lines: List<LyricsLine> = emptyList()
    private var style = WallpaperLyricsStyle()

    private var basePositionMs = 0L
    private var baseRealtimeMs = 0L
    private var playbackSpeed = 1f
    private var playing = false

    private val textures = HashMap<Int, LineTexture>()
    private val lineAlpha = HashMap<Int, Float>()
    private var layoutKey = ""
    private var anchorIndex = -1
    private var scrollOffset = 0f
    private var visibility = 0f
    private var lastError: String? = null

    /** One-line state dump for the debug profiler overlay. */
    fun debugSummary(): String {
        val position = currentPositionMs()
        val active = lines.indexOfLast { it.timestamp <= position }
        val words = lines.count { it.words.isNotEmpty() }
        return "Lyrics: ${if (style.enabled) "on" else "off"} lines=${lines.size} wordLines=$words " +
            "pos=$position active=$active playing=$playing tex=${textures.size} " +
            "vis=${"%.2f".format(java.util.Locale.US, visibility)}" +
            (lastError?.let { "\nLyrics error: $it" } ?: "")
    }

    fun setLyrics(newLines: List<LyricsLine>) {
        lines = newLines
        clearTextures()
        lineAlpha.clear()
        anchorIndex = -1
        scrollOffset = 0f
    }

    fun setStyle(newStyle: WallpaperLyricsStyle) {
        style = newStyle
        if (!newStyle.enabled) clearTextures()
    }

    fun setPlayback(positionMs: Long, updateRealtimeMs: Long, speed: Float, isPlaying: Boolean) {
        basePositionMs = positionMs
        baseRealtimeMs = updateRealtimeMs
        playbackSpeed = if (speed > 0f) speed else 1f
        playing = isPlaying
    }

    fun dispose() {
        clearTextures()
    }

    /** Draws onto the currently bound framebuffer; [batch] must use a pixel, y-up projection. */
    fun render(batch: SpriteBatch, screenWidth: Int, screenHeight: Int, delta: Float) {
        if (!style.enabled || lines.isEmpty() || screenWidth <= 0 || screenHeight <= 0) {
            visibility = 0f
            return
        }

        val frameAlpha = 1f - (1f - 0.12f).pow(delta * 60f)
        val wantVisible = !(style.hideWhenPaused && !playing)
        visibility += ((if (wantVisible) 1f else 0f) - visibility) * frameAlpha
        if (visibility < 0.01f) return

        var density = Gdx.graphics.density
        if (density < 1f) density = 2.5f
        val textPx = style.textSizeSp * density
        val margin = 28f * density
        val maxWidth = (screenWidth - 2f * margin).toInt().coerceAtLeast(1)
        val key = "$maxWidth|$textPx|${style.bold}|${style.alignment}|${style.shadow}"
        if (key != layoutKey) {
            clearTextures()
            layoutKey = key
        }

        val position = currentPositionMs()
        val active = lines.indexOfLast { it.timestamp <= position }
        val anchor = active.coerceAtLeast(0)
        val gap = textPx * 0.35f

        if (anchor != anchorIndex) {
            val previous = anchorIndex
            anchorIndex = anchor
            if (previous >= 0 && abs(previous - anchor) <= 2) {
                scrollOffset += distanceBetween(previous, anchor, textPx, maxWidth, gap)
            } else {
                scrollOffset = 0f
            }
        }
        scrollOffset += (0f - scrollOffset) * (1f - (1f - 0.14f).pow(delta * 60f))
        if (abs(scrollOffset) < 0.5f) scrollOffset = 0f

        val highlightActive = active >= 0 && !isInGap(active, position)
        val context = style.contextLines.coerceIn(0, 3)
        val first = (anchor - context - 1).coerceAtLeast(0)
        val last = (anchor + context + 1).coerceAtMost(lines.lastIndex)

        // Lay out the visible window around the anchor line (y-down screen coordinates).
        val tops = HashMap<Int, Float>()
        val anchorTex = obtainTexture(anchor, textPx, maxWidth) ?: return
        val anchorTop = screenHeight * style.verticalPosition.coerceIn(0.05f, 0.95f) -
            anchorTex.height / 2f + scrollOffset
        tops[anchor] = anchorTop
        var cursor = anchorTop
        for (i in anchor - 1 downTo first) {
            val tex = obtainTexture(i, textPx, maxWidth) ?: break
            cursor -= gap + tex.height
            tops[i] = cursor
        }
        cursor = anchorTop + anchorTex.height
        for (i in anchor + 1..last) {
            val tex = obtainTexture(i, textPx, maxWidth) ?: break
            tops[i] = cursor + gap
            cursor += gap + tex.height
        }

        val baseColor = style.color
        val r = android.graphics.Color.red(baseColor) / 255f
        val g = android.graphics.Color.green(baseColor) / 255f
        val b = android.graphics.Color.blue(baseColor) / 255f
        val globalAlpha = style.opacity.coerceIn(0f, 1f) * visibility

        batch.begin()
        batch.shader = null
        batch.enableBlending()
        // Android bitmaps upload premultiplied.
        batch.setBlendFunction(GL20.GL_ONE, GL20.GL_ONE_MINUS_SRC_ALPHA)

        for ((index, top) in tops) {
            val tex = textures[index] ?: continue
            val distance = abs(index - anchor)
            val target = when {
                distance == 0 && highlightActive -> 1f
                distance == 0 -> 0.45f
                distance <= context -> 0.38f - 0.1f * (distance - 1)
                else -> 0f
            }
            val current = lineAlpha[index] ?: 0f
            val alpha = current + (target - current) * frameAlpha
            lineAlpha[index] = alpha
            if (alpha < 0.01f) continue

            // Bitmaps span the full text width with alignment baked in, so they are always centered.
            val x = (screenWidth - tex.width) / 2f
            val yUp = screenHeight - top - tex.height
            val sweeping = index == active && highlightActive && style.wordSweep &&
                tex.rows.any { it.segments.isNotEmpty() }

            if (sweeping) {
                val lineAlphaScaled = alpha * globalAlpha
                val dimAlpha = 0.42f * lineAlphaScaled
                drawRegion(batch, tex, x, yUp, 0f, 0f, tex.width.toFloat(), tex.height.toFloat(), r, g, b, dimAlpha)
                val brightExtra = (lineAlphaScaled - dimAlpha).coerceAtLeast(0f)
                for (row in tex.rows) {
                    val sweepX = sweepPosition(row, position)
                    if (sweepX <= row.left) continue
                    drawRegion(batch, tex, x, yUp, row.left, row.top, sweepX, row.bottom, r, g, b, brightExtra)
                    // Soft leading edge.
                    val feather = textPx * 0.5f
                    val steps = 4
                    for (s in 0 until steps) {
                        val fx1 = sweepX + feather * s / steps
                        val fx2 = (sweepX + feather * (s + 1) / steps).coerceAtMost(row.right)
                        if (fx2 <= fx1) break
                        val fa = brightExtra * (1f - (s + 1f) / (steps + 1f))
                        drawRegion(batch, tex, x, yUp, fx1, row.top, fx2, row.bottom, r, g, b, fa)
                    }
                }
            } else {
                drawRegion(
                    batch, tex, x, yUp, 0f, 0f, tex.width.toFloat(), tex.height.toFloat(),
                    r, g, b, alpha * globalAlpha
                )
            }
        }

        batch.flush()
        batch.setBlendFunction(GL20.GL_SRC_ALPHA, GL20.GL_ONE_MINUS_SRC_ALPHA)
        batch.setColor(1f, 1f, 1f, 1f)
        batch.end()

        evictTextures(anchor - context - 3, anchor + context + 3)
    }

    private fun currentPositionMs(): Long {
        if (!playing || baseRealtimeMs <= 0L) return basePositionMs
        val elapsed = (SystemClock.elapsedRealtime() - baseRealtimeMs).coerceAtLeast(0L)
        return basePositionMs + (elapsed * playbackSpeed).toLong() + LOOKAHEAD_MS
    }

    /** True during a long instrumental break after [index] finished. */
    private fun isInGap(index: Int, position: Long): Boolean {
        val line = lines[index]
        val end = maxOf(line.endTimestamp, line.backgroundEndTimestamp)
        if (end <= line.timestamp) return false
        val next = lines.getOrNull(index + 1)?.timestamp ?: Long.MAX_VALUE
        return position > end + 2_500L && next - position > 2_000L
    }

    private fun distanceBetween(from: Int, to: Int, textPx: Float, maxWidth: Int, gap: Float): Float {
        if (from == to) return 0f
        val lo = minOf(from, to)
        val hi = maxOf(from, to)
        val loTex = obtainTexture(lo, textPx, maxWidth) ?: return 0f
        var distance = loTex.height / 2f
        for (i in lo + 1 until hi) {
            distance += gap + (obtainTexture(i, textPx, maxWidth)?.height ?: 0)
        }
        val hiTex = obtainTexture(hi, textPx, maxWidth) ?: return 0f
        distance += gap + hiTex.height / 2f
        // Moving forward: the new anchor starts lower on screen and scrolls up.
        return if (to > from) distance else -distance
    }

    private fun sweepPosition(row: Row, position: Long): Float {
        var x = row.left
        for (seg in row.segments) {
            if (position >= seg.endMs) {
                x = seg.right
            } else if (position >= seg.startMs) {
                val span = (seg.endMs - seg.startMs).coerceAtLeast(1L)
                val t = (position - seg.startMs).toFloat() / span
                return seg.left + (seg.right - seg.left) * t
            } else {
                break
            }
        }
        if (row.segments.isNotEmpty() && position >= row.segments.last().endMs) return row.right
        return x
    }

    private fun drawRegion(
        batch: SpriteBatch,
        tex: LineTexture,
        x: Float,
        yUp: Float,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        r: Float,
        g: Float,
        b: Float,
        alpha: Float
    ) {
        if (alpha <= 0f || right <= left || bottom <= top) return
        val w = tex.width.toFloat()
        val h = tex.height.toFloat()
        batch.setColor(r * alpha, g * alpha, b * alpha, alpha)
        batch.draw(
            tex.texture,
            x + left,
            yUp + (h - bottom),
            right - left,
            bottom - top,
            left / w,
            bottom / h,
            right / w,
            top / h
        )
    }

    private fun obtainTexture(index: Int, textPx: Float, maxWidth: Int): LineTexture? {
        textures[index]?.let { existing ->
            if (Gdx.gl.glIsTexture(existing.texture.textureObjectHandle)) return existing
            // GL context was recreated; the old handle is gone.
            textures.clear()
        }
        val line = lines.getOrNull(index) ?: return null
        val created = try {
            createLineTexture(line, textPx, maxWidth)
        } catch (e: Exception) {
            lastError = "${e.javaClass.simpleName}: ${e.message}"
            Gdx.app?.error("WallpaperLyrics", "Could not render line $index", e)
            null
        } ?: return null
        textures[index] = created
        return created
    }

    private fun createLineTexture(line: LyricsLine, textPx: Float, maxWidth: Int): LineTexture? {
        val typeface = Typeface.create(Typeface.DEFAULT, if (style.bold) Typeface.BOLD else Typeface.NORMAL)
        val alignment = when (style.alignment) {
            WallpaperLyricsStyle.Alignment.LEFT -> Layout.Alignment.ALIGN_NORMAL
            WallpaperLyricsStyle.Alignment.CENTER -> Layout.Alignment.ALIGN_CENTER
            WallpaperLyricsStyle.Alignment.RIGHT -> Layout.Alignment.ALIGN_OPPOSITE
        }
        val shadowRadius = if (style.shadow) textPx * 0.22f else 0f
        val pad = (maxOf(textPx * 0.2f, shadowRadius * 1.6f)).toInt()

        val mainPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.WHITE
            textSize = textPx
            this.typeface = typeface
            if (shadowRadius > 0f) setShadowLayer(shadowRadius, 0f, textPx * 0.06f, 0x8C000000.toInt())
        }
        val mainText = line.text
        val mainLayout = if (mainText.isNotBlank()) buildLayout(mainText, mainPaint, maxWidth, alignment) else null

        val bgText = line.background
        val bgPaint = TextPaint(mainPaint).apply {
            textSize = textPx * 0.72f
            alpha = 210
            this.typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
            if (shadowRadius > 0f) setShadowLayer(shadowRadius * 0.8f, 0f, textPx * 0.05f, 0x8C000000.toInt())
        }
        val bgLayout = if (!bgText.isNullOrBlank()) buildLayout(bgText, bgPaint, maxWidth, alignment) else null
        if (mainLayout == null && bgLayout == null) return null

        val bgGap = if (mainLayout != null && bgLayout != null) textPx * 0.15f else 0f
        val contentHeight = (mainLayout?.height ?: 0) + bgGap + (bgLayout?.height ?: 0)
        val width = maxWidth + pad * 2
        val height = (contentHeight + pad * 2).toInt().coerceAtLeast(1)

        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val rows = mutableListOf<Row>()
        try {
            val canvas = Canvas(bitmap)
            canvas.translate(pad.toFloat(), pad.toFloat())
            if (mainLayout != null) {
                mainLayout.draw(canvas)
                rows += buildRows(mainLayout, line.words, pad.toFloat(), pad.toFloat(), shadowRadius)
            }
            if (bgLayout != null) {
                val bgTop = (mainLayout?.height ?: 0) + bgGap
                canvas.translate(0f, bgTop)
                bgLayout.draw(canvas)
                rows += buildRows(bgLayout, line.backgroundWords, pad.toFloat(), pad + bgTop, shadowRadius)
            }
            val texture = uploadTexture(bitmap)
            return LineTexture(texture, width, height, rows)
        } finally {
            bitmap.recycle()
        }
    }

    private fun buildLayout(text: String, paint: TextPaint, width: Int, alignment: Layout.Alignment): StaticLayout =
        StaticLayout.Builder.obtain(text, 0, text.length, paint, width)
            .setAlignment(alignment)
            .setIncludePad(false)
            .setLineSpacing(0f, 1.05f)
            .build()

    private fun buildRows(
        layout: StaticLayout,
        words: List<LyricsWord>,
        dx: Float,
        dy: Float,
        shadowBleed: Float
    ): List<Row> {
        val textLength = layout.text.length
        val byLine = HashMap<Int, MutableList<Segment>>()
        for (word in words) {
            val start = word.startOffset.coerceIn(0, textLength)
            val end = word.endOffset.coerceIn(0, textLength)
            if (end <= start) continue
            val lineIdx = layout.getLineForOffset(start)
            val lineEnd = layout.getLineEnd(lineIdx)
            val x1 = layout.getPrimaryHorizontal(start)
            val x2 = if (end >= lineEnd) layout.getLineRight(lineIdx) else layout.getPrimaryHorizontal(end)
            val left = minOf(x1, x2) + dx
            val right = maxOf(x1, x2) + dx
            byLine.getOrPut(lineIdx) { mutableListOf() } +=
                Segment(left, right, word.startTimeMs, maxOf(word.endTimeMs, word.startTimeMs + 1))
        }
        // Extend each row so the swept region also covers the glyphs' baked-in shadow.
        val shadowPad = shadowBleed * 1.2f
        return (0 until layout.lineCount).map { i ->
            Row(
                top = layout.getLineTop(i) + dy - shadowPad,
                bottom = layout.getLineBottom(i) + dy + shadowPad,
                left = layout.getLineLeft(i) + dx - shadowPad,
                right = layout.getLineRight(i) + dx + shadowPad,
                segments = byLine[i].orEmpty().sortedBy { it.startMs }
            )
        }
    }

    private fun uploadTexture(bitmap: Bitmap): Texture {
        val pixmap = Pixmap(1, 1, Pixmap.Format.RGBA8888)
        try {
            val texture = Texture(pixmap, false)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture.textureObjectHandle)
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
            return texture
        } finally {
            pixmap.dispose()
        }
    }

    private fun evictTextures(keepFrom: Int, keepTo: Int) {
        if (textures.size <= (keepTo - keepFrom + 1)) return
        val iterator = textures.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.key < keepFrom || entry.key > keepTo) {
                entry.value.texture.dispose()
                iterator.remove()
                lineAlpha.remove(entry.key)
            }
        }
    }

    private fun clearTextures() {
        for (tex in textures.values) {
            try {
                tex.texture.dispose()
            } catch (_: Exception) {
            }
        }
        textures.clear()
        layoutKey = ""
    }

    private companion object {
        const val LOOKAHEAD_MS = 150L
    }
}
