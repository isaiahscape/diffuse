package com.depthware.lwp.diffuse.engine

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Build
import android.os.SystemClock
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.graphics.GL20
import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.graphics.Texture
import com.badlogic.gdx.graphics.g2d.SpriteBatch
import com.badlogic.gdx.graphics.glutils.ShaderProgram
import com.depthware.lwp.diffuse.ui.lyrics.LyricsLine
import com.depthware.lwp.diffuse.ui.lyrics.LyricsWord
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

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
    val weight: FontWeight = FontWeight.BOLD,
    /** Glow around sung words, 0 = off, 1 = strongest. */
    val glow: Float = 0.6f,
    /** Shifts lyrics timing; positive shows lyrics earlier. */
    val offsetMs: Int = 0,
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

    enum class FontWeight(val key: String, val value: Int) {
        LIGHT("light", 300),
        REGULAR("regular", 400),
        SEMIBOLD("semibold", 600),
        BOLD("bold", 700),
        BLACK("black", 900);

        companion object {
            fun fromKey(key: String?): FontWeight = entries.firstOrNull { it.key == key } ?: BOLD
        }
    }
}

/**
 * Draws synced lyrics on top of the wallpaper. Each line is laid out once with Android's text
 * stack (so any script renders) into a white texture with a baked soft shadow and glow halo.
 * Per frame each line follows its own spring (staggered so a line change ripples down the
 * list), inactive lines shrink, dim and blur with distance, and a shader lights the active
 * line word by word with a soft, slightly lifted edge. Songs with several singers put each
 * singer on one side of the column, and intros and long breaks show three waiting dots.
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
        val align: WallpaperLyricsStyle.Alignment,
        val rows: List<Row>
    )

    /** Critically damped spring (semi-implicit Euler, sub-stepped for stability). */
    private class Spring(var x: Float) {
        var v = 0f

        fun snap(value: Float) {
            x = value
            v = 0f
        }

        fun step(target: Float, omega: Float, dt: Float) {
            if (dt <= 0f) return
            val stiffness = omega * omega
            val damping = 2f * omega
            val steps = max(1, ceil(dt * 240f).toInt())
            val h = dt / steps
            repeat(steps) {
                val accel = -stiffness * (x - target) - damping * v
                v += accel * h
                x += v * h
            }
            if (abs(x - target) < 0.001f && abs(v) < 0.001f) snap(target)
        }
    }

    /**
     * Each line follows a pair of chained springs (a lead point eases toward the target and the
     * line follows the lead), which gives an S-curve: a soft start, no overshoot.
     */
    private class LineAnim(startY: Float, pending: Float, var delay: Float) {
        val lead = Spring(startY)
        val pos = Spring(startY)
        var springTargetY = startY
        var pendingY = pending
        val scale = Spring(INACTIVE_SCALE)
        var blur = 0f
        var alpha = 0f
        var glowLevel = 0f
    }

    private var lines: List<LyricsLine> = emptyList()
    private var style = WallpaperLyricsStyle()

    private var basePositionMs = 0L
    private var baseRealtimeMs = 0L
    private var playbackSpeed = 1f
    private var playing = false

    private var shader: ShaderProgram? = null
    private val textures = HashMap<Int, LineTexture>()
    private val anim = HashMap<Int, LineAnim>()
    private var layoutKey = ""
    private var anchorIndex = -1
    private var visibility = 0f
    private var lastError: String? = null

    /** Singer -> 0 (primary side) or 1 (opposite side); empty unless the song has 2+ singers. */
    private val agentSide = HashMap<String, Int>()
    /** Indexes (into [lines]) of "(…)" responses split off into their own opposite-side line. */
    private val responseLines = HashSet<Int>()

    // Waiting dots (intro / instrumental break); dotsSlot is the line they follow (-1 = intro).
    private var dotsSlot = NO_DOTS
    private val dotsLead = Spring(0f)
    private val dotsPos = Spring(0f)
    private var dotsLevel = 0f
    private var dotsFrom = 0L
    private var dotsTo = 0L
    private var dotsAlign = WallpaperLyricsStyle.Alignment.LEFT
    private var dotTexture: LineTexture? = null
    private var dotTexturePx = 0f

    private val rowUniforms = FloatArray(MAX_SWEEP_ROWS * 4)
    private val glowUniforms = FloatArray(MAX_GLOW_SEGMENTS * 8)

    /** One-line state dump for the debug profiler overlay. */
    fun debugSummary(): String {
        val position = currentPositionMs()
        val active = lines.indexOfLast { it.timestamp <= position }
        val words = lines.count { it.words.isNotEmpty() }
        return "Lyrics: ${if (style.enabled) "on" else "off"} lines=${lines.size} wordLines=$words " +
            "pos=$position active=$active playing=$playing tex=${textures.size} " +
            "duet=${agentSide.size}/${responseLines.size} " +
            "vis=${"%.2f".format(java.util.Locale.US, visibility)}" +
            (lastError?.let { "\nLyrics error: $it" } ?: "")
    }

    fun setLyrics(newLines: List<LyricsLine>) {
        lines = newLines
        clearTextures()
        anim.clear()
        anchorIndex = -1
        responseLines.clear()

        // Singers alternate sides in order of first appearance; lines without a singer (or
        // sung by a group, or background-only lines) stay on the primary side.
        agentSide.clear()
        val order = lines.mapNotNull { singerOf(it) }.distinct()
        if (order.size >= 2) {
            order.forEachIndexed { i, agent -> agentSide[agent] = i % 2 }
        } else {
            splitResponses()
        }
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
        shader?.dispose()
        shader = null
    }

    // region Duets

    private fun singerOf(line: LyricsLine): String? =
        line.agent?.takeUnless { it == "bg" || it.equals("v1000", ignoreCase = true) }

    /**
     * Lyrics without singer data still carry other voices as "(…)" parts, e.g. "Like the grapes
     * that thrive on the vine (Oye, Mariano's on his way)". When that part is a different phrase
     * rather than an echo of the line, it becomes a line of its own on the opposite side, so the
     * voices answer each other like an Apple Music duet.
     */
    private fun splitResponses() {
        val result = ArrayList<LyricsLine>(lines.size + 8)
        // Identity set: LyricsLine is a data class and two lines can be equal.
        val responses: MutableSet<LyricsLine> = java.util.Collections.newSetFromMap(java.util.IdentityHashMap())
        for (line in lines) {
            val bg = line.background
            if (bg.isNullOrBlank() || !isResponse(line.text, bg)) {
                result += line
                continue
            }
            val main = line.copy(
                background = null,
                backgroundWords = emptyList(),
                backgroundTimestamp = line.timestamp,
                backgroundEndTimestamp = line.timestamp,
                endTimestamp = max(line.timestamp, line.words.maxOfOrNull { it.endTimeMs } ?: line.endTimestamp)
            )
            val start = line.backgroundWords.firstOrNull()?.startTimeMs
                ?: line.backgroundTimestamp.takeIf { it > 0 } ?: line.timestamp
            val end = if (line.backgroundEndTimestamp > start) line.backgroundEndTimestamp else line.endTimestamp
            val response = LyricsLine(
                timestamp = max(start, line.timestamp),
                agent = null,
                text = bg,
                background = null,
                endTimestamp = end,
                words = line.backgroundWords
            )
            result += main
            result += response
            responses += response
        }
        if (responses.isEmpty()) return

        // Keep the list in start order (the active-line search depends on it); sortedBy is
        // stable, so ties keep the main line first.
        val sorted = result.sortedBy { it.timestamp }
        sorted.forEachIndexed { i, line -> if (line in responses) responseLines += i }
        lines = sorted
    }

    /** True when [background] is its own phrase, not an echo or ad-lib of the line. */
    private fun isResponse(main: String, background: String): Boolean {
        val mainWords = wordsOf(main).toHashSet()
        var content = 0
        var echoed = 0
        for (w in wordsOf(background)) {
            if (w in VOCALIZATIONS) continue
            content++
            if (w in mainWords) echoed++
        }
        return content > 0 && echoed * 2 < content
    }

    private fun wordsOf(text: String): List<String> {
        val out = mutableListOf<String>()
        val sb = StringBuilder()
        for (ch in text.lowercase() + " ") {
            if (ch.isLetterOrDigit() || ch == '\'' || ch == '’') {
                sb.append(if (ch == '’') '\'' else ch)
                continue
            }
            if (sb.isNotEmpty()) {
                out += sb.toString()
                sb.setLength(0)
            }
        }
        return out
    }

    /** True when lines sit on two sides of the column (a duet or split-off responses). */
    private val isDuet: Boolean
        get() = agentSide.isNotEmpty() || responseLines.isNotEmpty()

    /** Alignment of one line: the user's alignment, or its singer's side in a duet. */
    private fun lineAlign(index: Int): WallpaperLyricsStyle.Alignment {
        if (!isDuet) return style.alignment
        val primary = if (style.alignment == WallpaperLyricsStyle.Alignment.RIGHT) {
            WallpaperLyricsStyle.Alignment.RIGHT
        } else {
            WallpaperLyricsStyle.Alignment.LEFT
        }
        val secondary = if (primary == WallpaperLyricsStyle.Alignment.RIGHT) {
            WallpaperLyricsStyle.Alignment.LEFT
        } else {
            WallpaperLyricsStyle.Alignment.RIGHT
        }
        if (index in responseLines) return secondary
        val agent = lines.getOrNull(index)?.let { singerOf(it) }
        return if (agent != null && agentSide[agent] == 1) secondary else primary
    }

    // endregion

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
        val program = obtainShader() ?: return

        var density = Gdx.graphics.density
        if (density < 1f) density = 2.5f
        val textPx = style.textSizeSp * density
        val margin = 28f * density
        var columnWidth = min(screenWidth - 2f * margin, textPx * 30f)
        // On wide screens left/right lyrics share the screen with widgets: keep them to one
        // side and let long lines wrap onto a second row instead of running across.
        if (style.alignment != WallpaperLyricsStyle.Alignment.CENTER && screenWidth > screenHeight) {
            columnWidth = min(columnWidth, screenWidth * SIDE_COLUMN_FRACTION)
        }
        val maxWidth = columnWidth.toInt().coerceAtLeast(1)
        val key = "$maxWidth|$textPx|${style.weight}|${style.alignment}|${style.shadow}"
        if (key != layoutKey) {
            clearTextures()
            anim.clear() // snap to the new layout
            layoutKey = key
        }

        val dt = delta.coerceIn(0f, 0.1f)
        val position = currentPositionMs()
        val active = lines.indexOfLast { it.timestamp <= position }

        // Several lines can sound at once (duets, call-and-response, overlapping parts): the
        // newest started line plus any earlier one that has not finished yet. The list scrolls
        // to the earliest of them, like Apple Music.
        val activeSet = HashSet<Int>()
        if (active >= 0 && !isInGap(active, position)) activeSet += active
        for (i in active - 1 downTo max(0, active - MAX_OVERLAP_LINES)) {
            val prev = lines[i]
            val end = max(prev.endTimestamp, prev.backgroundEndTimestamp)
            if (end > prev.timestamp && position < end) activeSet += i
        }
        var anchor = max(0, active)
        for (i in activeSet) anchor = min(anchor, i)
        val gap = textPx * 0.45f

        // Instrumental intro or long break: three dots take the active slot, between the last
        // sung line and the next one.
        var dotsAfter = NO_DOTS
        var dotsFromMs = 0L
        var dotsToMs = 0L
        if (active < 0) {
            if (lines[0].timestamp >= INTRO_DOTS_MIN_MS) {
                dotsAfter = -1
                dotsToMs = lines[0].timestamp
            }
        } else if (active + 1 < lines.size) {
            var end = 0L
            for (i in active downTo max(0, active - MAX_OVERLAP_LINES)) {
                end = max(end, max(lines[i].endTimestamp, lines[i].backgroundEndTimestamp))
            }
            val next = lines[active + 1].timestamp
            if (end > lines[active].timestamp && next - end >= GAP_DOTS_MIN_MS && position >= end + 400) {
                dotsAfter = active
                dotsFromMs = end + 400
                dotsToMs = next
            }
        }
        if (dotsAfter != NO_DOTS) {
            activeSet.clear()
            anchor = dotsAfter + 1
        }

        var anchorChanged = false
        var enterShift = 0f
        var direction = 0
        if (anchor != anchorIndex) {
            val previous = anchorIndex
            anchorIndex = anchor
            if (previous >= 0 && abs(previous - anchor) <= 3 && anim.isNotEmpty()) {
                anchorChanged = true
                direction = if (anchor > previous) 1 else -1
                // Lines entering the window start where the old layout would have put them.
                enterShift = distanceBetween(previous, anchor, textPx, maxWidth, gap)
            } else {
                anim.clear() // first show or a seek: no animation
            }
        }

        val context = style.contextLines.coerceIn(0, 3)
        val first = max(0, anchor - context - 1)
        val last = min(lines.lastIndex, max(anchor + context + 1, active + 1))

        // Target layout around the anchor line (y-down screen coordinates, unscaled heights).
        val tops = LinkedHashMap<Int, Float>()
        val anchorTex = obtainTexture(anchor, textPx, maxWidth) ?: return
        val vpos = style.verticalPosition.coerceIn(0.05f, 0.95f)
        val anchorTop: Float
        var cursor: Float
        var dotsTop = 0f
        if (dotsAfter != NO_DOTS) {
            // The dots sit centred on the active slot; the next line waits just below them.
            val dotsH = dotsBlockHeight(textPx)
            dotsTop = screenHeight * vpos - dotsH / 2f
            anchorTop = dotsTop + dotsH + gap
            cursor = dotsTop
        } else {
            anchorTop = screenHeight * vpos - anchorTex.height / 2f
            cursor = anchorTop
        }
        tops[anchor] = anchorTop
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
        val fade = 1f - (1f - FADE_RATE).pow(dt * 60f)

        batch.shader = program
        batch.begin()
        batch.enableBlending()
        // Line textures are premultiplied.
        batch.setBlendFunction(GL20.GL_ONE, GL20.GL_ONE_MINUS_SRC_ALPHA)
        try {
            for ((index, targetY) in tops) {
                val tex = textures[index] ?: continue
                val distance = abs(index - anchor)
                val isActive = index in activeSet

                // Delay grows with distance in the direction of travel, so the list ripples.
                val stagger = when {
                    direction > 0 -> max(0, index - anchor) * STAGGER_SECONDS
                    direction < 0 -> max(0, anchor - index) * STAGGER_SECONDS
                    else -> 0f
                }

                val existing = anim[index]
                val a: LineAnim
                if (existing == null) {
                    val startY = targetY + if (anchorChanged) enterShift else 0f
                    a = LineAnim(startY, targetY, if (anchorChanged) stagger else 0f)
                    if (isActive) a.scale.snap(1f)
                    anim[index] = a
                } else {
                    a = existing
                    if (abs(a.pendingY - targetY) > 0.5f) {
                        a.pendingY = targetY
                        a.delay = if (anchorChanged) stagger else 0f
                    }
                }

                if (a.delay > 0f) a.delay -= dt
                if (a.delay <= 0f) a.springTargetY = a.pendingY
                a.lead.step(a.springTargetY, LEAD_OMEGA, dt)
                a.pos.step(a.lead.x, MOVE_OMEGA, dt)
                a.scale.step(if (isActive) 1f else INACTIVE_SCALE, SCALE_OMEGA, dt)

                val targetAlpha = when {
                    isActive -> 1f
                    distance == 0 -> 0.42f
                    distance <= context -> max(0.12f, 0.34f - 0.07f * (distance - 1))
                    else -> 0f
                }
                val targetBlur = if (isActive || distance == 0) 0f else min(textPx * 0.12f, textPx * 0.035f * distance)
                a.alpha += (targetAlpha - a.alpha) * fade
                a.blur += (targetBlur - a.blur) * fade
                a.glowLevel += ((if (isActive) 1f else 0f) - a.glowLevel) * fade
                if (a.alpha < 0.01f) continue

                val x = lineX(screenWidth, margin, maxWidth, tex)
                val s = a.scale.x
                val pad = (tex.width - maxWidth) / 2
                val originX = when (tex.align) {
                    WallpaperLyricsStyle.Alignment.LEFT -> x + pad
                    WallpaperLyricsStyle.Alignment.RIGHT -> x + tex.width - pad
                    WallpaperLyricsStyle.Alignment.CENTER -> x + tex.width / 2f
                }
                val y = a.pos.x
                val originY = y + tex.height / 2f
                val sweeping = isActive && style.wordSweep && tex.rows.any { it.segments.isNotEmpty() }
                drawLine(
                    batch, program, tex,
                    dstX = originX + (x - originX) * s,
                    dstY = originY + (y - originY) * s,
                    dstW = tex.width * s,
                    dstH = tex.height * s,
                    screenHeight = screenHeight,
                    r = r, g = g, b = b,
                    alpha = a.alpha * globalAlpha,
                    blurTexels = a.blur / max(0.1f, s),
                    unsungAlpha = if (sweeping) SUNG_DIM_ALPHA else 1f,
                    liftTexels = textPx * 0.05f,
                    sweeping = sweeping,
                    position = position,
                    featherTexels = textPx * 0.6f,
                    glowStrength = style.glow * a.glowLevel,
                    glowRadiusTexels = textPx * GLOW_RADIUS_EM
                )
            }

            drawDots(
                batch, program, dotsAfter, dotsTop, dotsFromMs, dotsToMs, position, dt, textPx,
                margin, maxWidth, r, g, b, globalAlpha, screenWidth, screenHeight
            )
        } finally {
            batch.flush()
            batch.setBlendFunction(GL20.GL_SRC_ALPHA, GL20.GL_ONE_MINUS_SRC_ALPHA)
            batch.setColor(1f, 1f, 1f, 1f)
            batch.end()
            batch.shader = null
        }

        evictTextures(anchor - context - 3, max(anchor + context + 3, last + 2))
    }

    // region Waiting dots

    private fun dotSize(textPx: Float) = textPx * 0.6f

    private fun dotsBlockHeight(textPx: Float) = textPx * 1.25f

    /**
     * Apple Music style waiting dots: three dots fill in one after another over the intro or
     * break, breathe gently, then swell and shrink away just before the next line.
     */
    private fun drawDots(
        batch: SpriteBatch,
        program: ShaderProgram,
        dotsAfter: Int,
        dotsTop: Float,
        from: Long,
        to: Long,
        position: Long,
        dt: Float,
        textPx: Float,
        margin: Float,
        maxWidth: Int,
        r: Float,
        g: Float,
        b: Float,
        globalAlpha: Float,
        screenWidth: Int,
        screenHeight: Int
    ) {
        val showing = dotsAfter != NO_DOTS
        if (showing) {
            if (dotsSlot != dotsAfter || dotsLevel <= 0.01f) {
                // A new intro/break: appear in place (the lines move around them).
                dotsSlot = dotsAfter
                dotsLead.snap(dotsTop)
                dotsPos.snap(dotsTop)
            }
            dotsFrom = from
            dotsTo = to
            dotsAlign = lineAlign(min(lines.lastIndex, dotsAfter + 1))
            dotsLead.step(dotsTop, LEAD_OMEGA, dt)
            dotsPos.step(dotsLead.x, MOVE_OMEGA, dt)
        }
        // Fade in over ~0.3 s; once the line starts, the exit below has already shrunk them.
        val rate = 1f - (1f - 0.12f).pow(dt * 60f)
        dotsLevel += ((if (showing) 1f else 0f) - dotsLevel) * rate
        if (dotsLevel < 0.01f) {
            dotsSlot = NO_DOTS
            return
        }

        val span = max(1L, dotsTo - dotsFrom)
        val exitMs = 650L
        val progress = clamp01((position - dotsFrom) / max(1L, span - exitMs).toFloat())
        // Breathing, then a short swell and shrink right before the line comes in.
        val breathe = 1f + 0.07f * sin(position / 1000.0 * PI * 2.0 / 2.4).toFloat()
        val exitT = clamp01((position - (dotsTo - exitMs)) / exitMs.toFloat())
        val exitScale = if (exitT < 0.35f) {
            1f + 0.18f * smoothStep(exitT / 0.35f)
        } else {
            1.18f * (1f - smoothStep((exitT - 0.35f) / 0.65f))
        }
        val groupScale = breathe * exitScale * (0.6f + 0.4f * dotsLevel)
        val groupAlpha = dotsLevel * (1f - smoothStep(max(0f, exitT - 0.5f) / 0.5f))
        if (groupScale <= 0.01f || groupAlpha <= 0.01f) return

        val dot = obtainDotTexture(textPx) ?: return
        val size = dotSize(textPx)
        val spacing = size * 0.55f
        val groupWidth = 3f * size + 2f * spacing
        val columnLeft = columnLeft(screenWidth, margin, maxWidth)
        // Grow from the aligned edge, like the lines do.
        val originX: Float
        val groupLeft: Float
        when (dotsAlign) {
            WallpaperLyricsStyle.Alignment.LEFT -> {
                originX = columnLeft
                groupLeft = columnLeft
            }
            WallpaperLyricsStyle.Alignment.RIGHT -> {
                originX = columnLeft + maxWidth
                groupLeft = columnLeft + maxWidth - groupWidth
            }
            WallpaperLyricsStyle.Alignment.CENTER -> {
                originX = columnLeft + maxWidth / 2f
                groupLeft = columnLeft + (maxWidth - groupWidth) / 2f
            }
        }
        val centerY = dotsPos.x + dotsBlockHeight(textPx) / 2f

        for (k in 0 until 3) {
            val fill = smoothStep(clamp01(progress * 3f - k))
            val alpha = (0.28f + 0.72f * fill) * groupAlpha * globalAlpha
            var cx = groupLeft + size / 2f + k * (size + spacing)
            cx = originX + (cx - originX) * groupScale
            val drawn = dot.width * groupScale
            drawLine(
                batch, program, dot,
                dstX = cx - drawn / 2f,
                dstY = centerY - drawn / 2f,
                dstW = drawn,
                dstH = drawn,
                screenHeight = screenHeight,
                r = r, g = g, b = b,
                alpha = alpha,
                blurTexels = 0f,
                unsungAlpha = 1f,
                liftTexels = 0f,
                sweeping = false,
                position = position,
                featherTexels = 0f,
                glowStrength = style.glow * fill * 0.8f,
                glowRadiusTexels = textPx * GLOW_RADIUS_EM
            )
        }
    }

    private fun obtainDotTexture(textPx: Float): LineTexture? {
        dotTexture?.let { existing ->
            if (dotTexturePx == textPx && Gdx.gl.glIsTexture(existing.texture.textureObjectHandle)) return existing
            disposeQuietly(existing)
            dotTexture = null
        }
        try {
            val size = dotSize(textPx)
            val shadowRadius = if (style.shadow) textPx * 0.22f else 0f
            val pad = ceil(max(textPx * 0.38f, shadowRadius * 1.6f)).toInt()
            val side = ceil(size).toInt() + pad * 2
            val bitmap = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
            try {
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.WHITE }
                Canvas(bitmap).drawOval(pad.toFloat(), pad.toFloat(), pad + size, pad + size, paint)
                val pixels = composePremultiplied(bitmap, shadowRadius, textPx * 0.06f, textPx * GLOW_RADIUS_EM)
                dotTexture = LineTexture(uploadTexture(pixels, side, side), side, side, WallpaperLyricsStyle.Alignment.CENTER, emptyList())
                dotTexturePx = textPx
            } finally {
                bitmap.recycle()
            }
        } catch (e: Exception) {
            lastError = "${e.javaClass.simpleName}: ${e.message}"
            Gdx.app?.error("WallpaperLyrics", "Could not render dots", e)
        }
        return dotTexture
    }

    // endregion

    private fun columnLeft(screenWidth: Int, margin: Float, maxWidth: Int): Float = when (style.alignment) {
        WallpaperLyricsStyle.Alignment.LEFT -> margin
        WallpaperLyricsStyle.Alignment.RIGHT -> screenWidth - margin - maxWidth
        WallpaperLyricsStyle.Alignment.CENTER -> (screenWidth - maxWidth) / 2f
    }

    /**
     * Every texture spans the whole column (plus padding) with its line's alignment baked in,
     * so all lines share the column's left edge.
     */
    private fun lineX(screenWidth: Int, margin: Float, maxWidth: Int, tex: LineTexture): Float {
        val pad = (tex.width - maxWidth) / 2
        return (columnLeft(screenWidth, margin, maxWidth) - pad).roundToInt().toFloat()
    }

    private fun currentPositionMs(): Long {
        if (!playing || baseRealtimeMs <= 0L) return basePositionMs + style.offsetMs
        val elapsed = (SystemClock.elapsedRealtime() - baseRealtimeMs).coerceAtLeast(0L)
        return basePositionMs + (elapsed * playbackSpeed).toLong() + style.offsetMs + LOOKAHEAD_MS
    }

    /** True during a long instrumental break after [index] finished. */
    private fun isInGap(index: Int, position: Long): Boolean {
        val line = lines[index]
        val end = max(line.endTimestamp, line.backgroundEndTimestamp)
        if (end <= line.timestamp) return false
        val next = lines.getOrNull(index + 1)?.timestamp ?: Long.MAX_VALUE
        return position > end + 2_500L && next - position > 2_000L
    }

    private fun distanceBetween(from: Int, to: Int, textPx: Float, maxWidth: Int, gap: Float): Float {
        if (from == to) return 0f
        val lo = min(from, to)
        val hi = max(from, to)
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

    /** Sweep edge x in texture pixels; rows without timed words count as fully sung. */
    private fun sweepPosition(row: Row, position: Long): Float {
        if (row.segments.isEmpty()) return SWEEP_ALL
        if (position < row.segments[0].startMs) return SWEEP_NONE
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
        if (position >= row.segments.last().endMs) return SWEEP_ALL
        return x
    }

    private class HeldGlow(val intensity: Float, val left: Float, val right: Float, val top: Float, val bottom: Float)

    /**
     * Long held words get an extra glow that swells while the word is sung and fades out
     * shortly after. Strongest first.
     */
    private fun heldWordGlows(tex: LineTexture, position: Long): List<HeldGlow> {
        val result = mutableListOf<HeldGlow>()
        val fadeOutMs = 600f
        for (row in tex.rows) {
            for (seg in row.segments) {
                if (position < seg.startMs || position > seg.endMs + fadeOutMs) continue
                val duration = (seg.endMs - seg.startMs).toFloat()
                val emphasis = ((duration - 350f) / 1150f).coerceIn(0f, 1f)
                if (emphasis <= 0f) continue
                val rise = min(1f, (position - seg.startMs) / min(duration, 700f))
                val fall = if (position > seg.endMs) 1f - (position - seg.endMs) / fadeOutMs else 1f
                val intensity = emphasis * rise * fall
                if (intensity <= 0.01f) continue
                result += HeldGlow(intensity, seg.left, seg.right, row.top, row.bottom)
            }
        }
        result.sortByDescending { it.intensity }
        return result
    }

    // region Drawing

    private fun obtainShader(): ShaderProgram? {
        shader?.let { return if (it.isCompiled) it else null }
        val program = ShaderProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        if (!program.isCompiled) {
            lastError = "Shader: ${program.log}"
            Gdx.app?.error("WallpaperLyrics", "Lyrics shader compilation failed:\n${program.log}")
        }
        shader = program
        return if (program.isCompiled) program else null
    }

    /**
     * Draws a whole line texture at ([dstX], [dstY]) (y-down screen pixels). When [sweeping],
     * the shader lights each row up to its sweep edge and dims the rest to [unsungAlpha].
     */
    private fun drawLine(
        batch: SpriteBatch,
        program: ShaderProgram,
        tex: LineTexture,
        dstX: Float,
        dstY: Float,
        dstW: Float,
        dstH: Float,
        screenHeight: Int,
        r: Float,
        g: Float,
        b: Float,
        alpha: Float,
        blurTexels: Float,
        unsungAlpha: Float,
        liftTexels: Float,
        sweeping: Boolean,
        position: Long,
        featherTexels: Float,
        glowStrength: Float,
        glowRadiusTexels: Float
    ) {
        if (alpha <= 0f || dstW <= 0f || dstH <= 0f) return
        // Uniforms apply to everything drawn since the last flush.
        batch.flush()

        var rowCount = 0
        if (sweeping) {
            rowCount = min(MAX_SWEEP_ROWS, tex.rows.size)
            for (i in 0 until rowCount) {
                val row = tex.rows[i]
                rowUniforms[i * 4] = row.top
                rowUniforms[i * 4 + 1] = row.bottom
                rowUniforms[i * 4 + 2] = sweepPosition(row, position)
                rowUniforms[i * 4 + 3] = 0f
            }
        }
        var glowBase = 0f
        var glowCount = 0
        if (glowStrength > 0.005f) {
            glowBase = glowStrength * GLOW_BASE
            if (sweeping) {
                val held = heldWordGlows(tex, position)
                glowCount = min(MAX_GLOW_SEGMENTS, held.size)
                for (i in 0 until glowCount) {
                    val h = held[i]
                    glowUniforms[i * 8] = h.left
                    glowUniforms[i * 8 + 1] = h.right
                    glowUniforms[i * 8 + 2] = h.top
                    glowUniforms[i * 8 + 3] = h.bottom
                    glowUniforms[i * 8 + 4] = h.intensity * glowStrength
                    glowUniforms[i * 8 + 5] = 0f
                    glowUniforms[i * 8 + 6] = 0f
                    glowUniforms[i * 8 + 7] = 0f
                }
            }
        }

        program.setUniformf("u_tex", tex.width.toFloat(), tex.height.toFloat(), unsungAlpha, if (sweeping) liftTexels else 0f)
        program.setUniformf("u_sweep", featherTexels, rowCount.toFloat(), if (sweeping) 1f else 0f, blurTexels)
        if (rowCount > 0) program.setUniform4fv("u_rows", rowUniforms, 0, rowCount * 4)
        program.setUniformf("u_glow", glowBase, glowCount.toFloat(), 0f, glowRadiusTexels)
        if (glowCount > 0) program.setUniform4fv("u_glowSeg", glowUniforms, 0, glowCount * 8)

        batch.setColor(r * alpha, g * alpha, b * alpha, alpha)
        val yUp = screenHeight - dstY - dstH
        // Bitmap rows start at v = 0, so flip v to keep the texture upright.
        batch.draw(tex.texture, dstX, yUp, dstW, dstH, 0f, 1f, 1f, 0f)
    }

    // endregion

    // region Line textures

    private fun obtainTexture(index: Int, textPx: Float, maxWidth: Int): LineTexture? {
        textures[index]?.let { existing ->
            if (Gdx.gl.glIsTexture(existing.texture.textureObjectHandle)) return existing
            // GL context was recreated; the old handles are gone.
            textures.clear()
            dotTexture = null
        }
        val line = lines.getOrNull(index) ?: return null
        val created = try {
            createLineTexture(line, lineAlign(index), textPx, maxWidth)
        } catch (e: Exception) {
            lastError = "${e.javaClass.simpleName}: ${e.message}"
            Gdx.app?.error("WallpaperLyrics", "Could not render line $index", e)
            null
        } ?: return null
        textures[index] = created
        return created
    }

    private fun createLineTexture(
        line: LyricsLine,
        lineAlign: WallpaperLyricsStyle.Alignment,
        textPx: Float,
        maxWidth: Int
    ): LineTexture? {
        val typeface = typefaceFor(style.weight)
        val alignment = when (lineAlign) {
            WallpaperLyricsStyle.Alignment.LEFT -> Layout.Alignment.ALIGN_NORMAL
            WallpaperLyricsStyle.Alignment.CENTER -> Layout.Alignment.ALIGN_CENTER
            WallpaperLyricsStyle.Alignment.RIGHT -> Layout.Alignment.ALIGN_OPPOSITE
        }
        // Duet sides wrap narrower than the column so the two sides read apart.
        val wrapMax = if (isDuet) (maxWidth * DUET_WRAP_FRACTION).toInt().coerceAtLeast(1) else maxWidth
        val shadowRadius = if (style.shadow) textPx * 0.22f else 0f
        // Room for the drop shadow and the glow halo baked into the texture.
        val pad = ceil(max(textPx * 0.38f, shadowRadius * 1.6f)).toInt()

        val mainPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.WHITE
            textSize = textPx
            this.typeface = typeface
        }
        val mainText = line.text
        val mainLayout = if (mainText.isNotBlank()) buildLayout(mainText, mainPaint, wrapMax, alignment) else null

        // Background vocals use the same weight as the main line, just smaller.
        val bgText = line.background
        val bgPaint = TextPaint(mainPaint).apply {
            textSize = textPx * 0.72f
            alpha = 210
        }
        val bgLayout = if (!bgText.isNullOrBlank()) buildLayout(bgText, bgPaint, wrapMax, alignment) else null
        if (mainLayout == null && bgLayout == null) return null

        val bgGap = if (mainLayout != null && bgLayout != null) textPx * 0.15f else 0f
        val contentHeight = (mainLayout?.height ?: 0) + bgGap + (bgLayout?.height ?: 0)
        val width = maxWidth + pad * 2
        val height = (contentHeight + pad * 2).toInt().coerceAtLeast(1)
        // The narrower wrap box sits on the aligned side of the full-width column.
        val dx = pad + alignOffset(lineAlign, maxWidth, wrapMax)
        val shadowPad = shadowRadius * 1.2f

        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val rows = mutableListOf<Row>()
        try {
            val canvas = Canvas(bitmap)
            canvas.translate(dx, pad.toFloat())
            if (mainLayout != null) {
                mainLayout.draw(canvas)
                rows += buildRows(mainLayout, line.words, dx, pad.toFloat(), shadowPad)
            }
            if (bgLayout != null) {
                val bgTop = (mainLayout?.height ?: 0) + bgGap
                canvas.translate(0f, bgTop)
                bgLayout.draw(canvas)
                rows += buildRows(bgLayout, line.backgroundWords, dx, pad + bgTop, shadowPad)
            }
            val pixels = composePremultiplied(bitmap, shadowRadius, textPx * 0.06f, textPx * GLOW_RADIUS_EM)
            return LineTexture(uploadTexture(pixels, width, height), width, height, lineAlign, rows)
        } finally {
            bitmap.recycle()
        }
    }

    private fun alignOffset(align: WallpaperLyricsStyle.Alignment, columnWidth: Int, boxWidth: Int): Float {
        val spare = max(0, columnWidth - boxWidth).toFloat()
        return when (align) {
            WallpaperLyricsStyle.Alignment.LEFT -> 0f
            WallpaperLyricsStyle.Alignment.RIGHT -> spare
            WallpaperLyricsStyle.Alignment.CENTER -> spare / 2f
        }
    }

    private fun typefaceFor(weight: WallpaperLyricsStyle.FontWeight): Typeface =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            Typeface.create(Typeface.DEFAULT, weight.value, false)
        } else {
            when (weight) {
                WallpaperLyricsStyle.FontWeight.LIGHT -> Typeface.create("sans-serif-light", Typeface.NORMAL)
                WallpaperLyricsStyle.FontWeight.REGULAR -> Typeface.create("sans-serif", Typeface.NORMAL)
                WallpaperLyricsStyle.FontWeight.SEMIBOLD -> Typeface.create("sans-serif-medium", Typeface.NORMAL)
                WallpaperLyricsStyle.FontWeight.BOLD -> Typeface.create("sans-serif", Typeface.BOLD)
                WallpaperLyricsStyle.FontWeight.BLACK -> Typeface.create("sans-serif-black", Typeface.NORMAL)
            }
        }

    /** Balanced breaking gives rows of about equal length instead of a full row plus a short leftover. */
    private fun buildLayout(text: String, paint: TextPaint, width: Int, alignment: Layout.Alignment): StaticLayout =
        StaticLayout.Builder.obtain(text, 0, text.length, paint, width)
            .setAlignment(alignment)
            .setIncludePad(false)
            .setLineSpacing(0f, 1.05f)
            .setBreakStrategy(Layout.BREAK_STRATEGY_BALANCED)
            .build()

    private fun buildRows(
        layout: StaticLayout,
        words: List<LyricsWord>,
        dx: Float,
        dy: Float,
        shadowPad: Float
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

    /**
     * Turns the white-on-transparent text bitmap into premultiplied RGBA with a soft drop
     * shadow (white text over a blurred black shadow), ready to be tinted in the shader. Red
     * and blue hold the text coverage; green holds a wide blur of it, the glow halo the
     * shader adds.
     */
    private fun composePremultiplied(bitmap: Bitmap, shadowRadius: Float, shadowDy: Float, glowRadius: Float): ByteArray {
        val w = bitmap.width
        val h = bitmap.height
        val argb = IntArray(w * h)
        bitmap.getPixels(argb, 0, w, 0, 0, w, h)
        val textA = FloatArray(w * h) { (argb[it] ushr 24) / 255f }

        var shadowA: FloatArray? = null
        if (shadowRadius > 0.5f) {
            val shadow = FloatArray(w * h)
            val dy = shadowDy.roundToInt()
            for (y in 0 until h) {
                val sy = y - dy
                if (sy < 0 || sy >= h) continue
                System.arraycopy(textA, sy * w, shadow, y * w, w)
            }
            boxBlur3(shadow, w, h, max(1, (shadowRadius * 0.5f).roundToInt()))
            shadowA = shadow
        }

        val glowA = textA.copyOf()
        boxBlur3(glowA, w, h, max(1, (glowRadius / 3f).roundToInt()))

        val out = ByteArray(w * h * 4)
        for (i in 0 until w * h) {
            val ta = textA[i]
            val sa = if (shadowA != null) shadowA[i] * 0.55f else 0f
            val outA = ta + sa * (1f - ta)
            val c = (min(1f, ta) * 255f).roundToInt().toByte()
            val o = i * 4
            out[o] = c
            out[o + 1] = (min(1f, glowA[i] * 1.5f) * 255f).roundToInt().toByte()
            out[o + 2] = c
            out[o + 3] = (min(1f, outA) * 255f).roundToInt().toByte()
        }
        return out
    }

    /** Three box blur passes, close to a Gaussian. */
    private fun boxBlur3(data: FloatArray, w: Int, h: Int, r: Int) {
        val tmp = FloatArray(w * h)
        repeat(3) {
            boxBlurH(data, tmp, w, h, r)
            boxBlurV(tmp, data, w, h, r)
        }
    }

    private fun boxBlurH(src: FloatArray, dst: FloatArray, w: Int, h: Int, r: Int) {
        val inv = 1f / (2 * r + 1)
        for (y in 0 until h) {
            val o = y * w
            var acc = 0f
            for (x in -r..r) acc += src[o + x.coerceIn(0, w - 1)]
            for (x in 0 until w) {
                dst[o + x] = acc * inv
                acc += src[o + min(w - 1, x + r + 1)] - src[o + max(0, x - r)]
            }
        }
    }

    private fun boxBlurV(src: FloatArray, dst: FloatArray, w: Int, h: Int, r: Int) {
        val inv = 1f / (2 * r + 1)
        for (x in 0 until w) {
            var acc = 0f
            for (y in -r..r) acc += src[y.coerceIn(0, h - 1) * w + x]
            for (y in 0 until h) {
                dst[y * w + x] = acc * inv
                acc += src[min(h - 1, y + r + 1) * w + x] - src[max(0, y - r) * w + x]
            }
        }
    }

    private fun uploadTexture(pixels: ByteArray, width: Int, height: Int): Texture {
        val pixmap = Pixmap(width, height, Pixmap.Format.RGBA8888)
        try {
            val buffer = pixmap.pixels
            buffer.clear()
            buffer.put(pixels)
            buffer.position(0)
            val texture = Texture(pixmap, false)
            texture.setFilter(Texture.TextureFilter.Linear, Texture.TextureFilter.Linear)
            texture.setWrap(Texture.TextureWrap.ClampToEdge, Texture.TextureWrap.ClampToEdge)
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
                anim.remove(entry.key)
            }
        }
    }

    private fun disposeQuietly(tex: LineTexture) {
        try {
            tex.texture.dispose()
        } catch (_: Exception) {
        }
    }

    private fun clearTextures() {
        for (tex in textures.values) disposeQuietly(tex)
        textures.clear()
        dotTexture?.let { disposeQuietly(it) }
        dotTexture = null
        layoutKey = ""
    }

    // endregion

    private fun clamp01(v: Float) = v.coerceIn(0f, 1f)

    private fun smoothStep(t: Float): Float {
        val c = clamp01(t)
        return c * c * (3f - 2f * c)
    }

    private companion object {
        const val LOOKAHEAD_MS = 150L

        const val MAX_SWEEP_ROWS = 8
        const val MAX_GLOW_SEGMENTS = 4

        // Line motion: chained critically damped springs, ~0.45 s to settle. Lines further
        // from the active one start later, so a line change ripples down the list.
        const val LEAD_OMEGA = 24f
        const val MOVE_OMEGA = 14f
        const val SCALE_OMEGA = 12f
        /** Per-60 fps-frame approach rate for alpha, blur and glow fades. */
        const val FADE_RATE = 0.09f
        const val STAGGER_SECONDS = 0.05f
        const val INACTIVE_SCALE = 0.94f

        // Glow: a soft halo (baked blur of the glyphs) added around sung text. Every sung word
        // gets GLOW_BASE; long held words swell up to full strength.
        const val GLOW_RADIUS_EM = 0.3f
        const val GLOW_BASE = 0.35f

        /** Duet sides wrap narrower than the column so they read apart. */
        const val DUET_WRAP_FRACTION = 0.8f
        /** How far back a still-sounding line can stay lit next to the newest one. */
        const val MAX_OVERLAP_LINES = 3
        /** Max column width for left/right alignment on wide screens. */
        const val SIDE_COLUMN_FRACTION = 0.5f
        /** Unsung part of the active line. */
        const val SUNG_DIM_ALPHA = 0.5f

        /** Filler sounds that don't make a "(…)" part a phrase of its own. */
        val VOCALIZATIONS = hashSetOf(
            "oh", "ohh", "ooh", "oooh", "ah", "ahh", "aah", "uh", "uhh", "mm", "mmm", "hmm", "la", "na", "da",
            "yeah", "yeh", "yea", "ya", "woah", "whoa", "woo", "ooo", "hey", "ay", "ayy", "eh", "ha", "huh", "no"
        )

        const val NO_DOTS = Int.MIN_VALUE
        const val INTRO_DOTS_MIN_MS = 3_000L
        const val GAP_DOTS_MIN_MS = 7_000L

        // Kept within mediump range for GPUs without highp fragment precision.
        const val SWEEP_NONE = -10_000f
        const val SWEEP_ALL = 10_000f

        const val VERTEX_SHADER = """
uniform mat4 u_projTrans;
attribute vec4 a_position;
attribute vec2 a_texCoord0;
attribute vec4 a_color;
varying vec4 v_color;
varying vec2 v_texCoord;
void main() {
    gl_Position = u_projTrans * a_position;
    v_texCoord = a_texCoord0;
    v_color = a_color;
}
"""

        // Per pixel: find the text row, compute how far the word sweep has lit it (soft
        // leading edge), lift lit glyphs slightly, blur lines away from the active one, and add
        // the glow halo around sung text. v_color is the premultiplied tint.
        const val FRAGMENT_SHADER = """
#ifdef GL_ES
#ifdef GL_FRAGMENT_PRECISION_HIGH
precision highp float;
#else
precision mediump float;
#endif
#endif
varying vec4 v_color;
varying vec2 v_texCoord;
uniform sampler2D u_texture;
uniform vec4 u_tex;        // texture w, h, unsung alpha factor, lift in texels
uniform vec4 u_sweep;      // feather in texels, row count, sweep enabled, blur in texels
uniform vec4 u_rows[8];    // per row: top, bottom, sweep x, unused
uniform vec4 u_glow;       // base glow, segment count, unused, falloff in texels
uniform vec4 u_glowSeg[8]; // per segment: (left, right, top, bottom), (intensity, 0, 0, 0)

vec4 sampleBlurred(vec2 uv, float blur) {
    vec4 centre = texture2D(u_texture, uv);
    if (blur < 0.35) return centre;
    vec2 texel = 1.0 / u_tex.xy;
    vec4 acc = centre;
    float wsum = 1.0;
    for (int i = 0; i < 12; i++) {
        float fi = float(i);
        float r = sqrt((fi + 0.5) / 12.0) * blur;
        float ang = fi * 2.39996323;
        float w = exp(-2.0 * r * r / (blur * blur));
        acc += texture2D(u_texture, uv + vec2(cos(ang), sin(ang)) * r * texel) * w;
        wsum += w;
    }
    return acc / wsum;
}

void main() {
    float lit = 1.0;
    vec2 tp = v_texCoord * u_tex.xy;
    if (u_sweep.z > 0.5) {
        int rowCount = int(u_sweep.y + 0.5);
        float bestD = 10000.0;
        float sx = 10000.0;
        for (int i = 0; i < 8; i++) {
            if (i >= rowCount) break;
            vec4 r = u_rows[i];
            float d = tp.y < r.x ? r.x - tp.y : (tp.y > r.y ? tp.y - r.y : 0.0);
            if (d < bestD) { bestD = d; sx = r.z; }
        }
        float f = u_sweep.x;
        lit = 1.0 - smoothstep(sx - f * 0.35, sx + f * 0.65, tp.x);
    }
    vec2 suv = v_texCoord + vec2(0.0, u_tex.w * lit / u_tex.y);
    // b = text coverage, g = glow halo, a = text + shadow coverage.
    vec4 s = sampleBlurred(suv, u_sweep.w);
    vec4 c = vec4(v_color.rgb * s.b, v_color.a * s.a) * mix(u_tex.z, 1.0, lit);

    float glow = u_glow.x * lit;
    int segs = int(u_glow.y + 0.5);
    float R = u_glow.w;
    for (int k = 0; k < 4; k++) {
        if (k >= segs) break;
        vec4 r = u_glowSeg[k * 2];
        float wx = smoothstep(r.x - R, r.x, tp.x) * (1.0 - smoothstep(r.y, r.y + R, tp.x));
        float wy = smoothstep(r.z - R, r.z, tp.y) * (1.0 - smoothstep(r.w, r.w + R, tp.y));
        glow += u_glowSeg[k * 2 + 1].x * wx * wy;
    }
    // Additive light (alpha untouched) so the halo brightens whatever is behind it. Kept off
    // the glyphs themselves so held words glow without washing out.
    c.rgb += v_color.rgb * s.g * (1.0 - s.b) * min(glow, 1.0) * 0.8;
    gl_FragColor = c;
}
"""
    }
}
