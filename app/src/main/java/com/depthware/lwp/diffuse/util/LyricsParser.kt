package com.depthware.lwp.diffuse.util

import com.depthware.lwp.diffuse.ui.lyrics.Lyrics
import com.depthware.lwp.diffuse.ui.lyrics.LyricsLine
import com.depthware.lwp.diffuse.ui.lyrics.LyricsWord
import org.json.JSONArray
import org.json.JSONObject
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource
import java.io.StringReader
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.roundToLong

object LyricsParser {

    private val timeTagRegex = Regex("""\[(\d+):(\d{2})(?:[.:](\d{1,3}))?]""")
    private val inlineWordTagRegex = Regex("""<(\d+):(\d{2})(?:[.:](\d{1,3}))?>""")
    private val offsetTagRegex = Regex("""^\[offset:([+-]?\d+)]$""", RegexOption.IGNORE_CASE)
    private val metadataTagRegex = Regex("""^\[[a-zA-Z#]+:[^]]*]$""")
    private val voicePrefixRegex = Regex("""^(v1|v2|1|2|M|F|D)\s*:\s*(.*)$""")
    private val bgBracketRegex = Regex("""\[bg:\s*(.*?)]""", RegexOption.IGNORE_CASE)
    private val yrcLineHeaderRegex = Regex("""^\[(\d+),(\d+)]""")
    private val yrcWordRegex = Regex("""\((\d+),(\d+),-?\d+\)(.*?)(?=\(\d+,\d+,-?\d+\)|$)""")

    fun parse(raw: String?): Lyrics {
        if (raw.isNullOrBlank()) return Lyrics.Empty
        val trimmed = raw.trim()
        if (trimmed.startsWith("<") && trimmed.contains("<tt")) {
            val ttml = parseTtml(trimmed)
            if (ttml.lyrics.isNotEmpty()) return ttml
        }
        val lrc = parseLrc(trimmed)
        if (lrc.lyrics.isNotEmpty()) return lrc
        return parsePlain(trimmed)
    }

    fun parseLrc(raw: String): Lyrics {
        val lines = raw.lines()
        val parsed = mutableListOf<LyricsLine>()
        var offsetMs = 0L

        for (rawLine in lines) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue

            val offsetMatch = offsetTagRegex.matchEntire(line)
            if (offsetMatch != null) {
                offsetMs = offsetMatch.groupValues[1].toLongOrNull() ?: 0L
                continue
            }

            val timeMatches = timeTagRegex.findAll(line).toList()
            if (timeMatches.isEmpty()) {
                if (metadataTagRegex.matches(line)) continue
                continue
            }

            val contentStart = timeMatches.last().range.last + 1
            var rawBody = line.substring(contentStart).trim()

            var background: String? = null
            val bgMatch = bgBracketRegex.find(rawBody)
            if (bgMatch != null) {
                background = bgMatch.groupValues[1].trim().ifEmpty { null }
                rawBody = bgBracketRegex.replace(rawBody, "").trim()
            }

            var agent: String? = null
            val voiceMatch = voicePrefixRegex.matchEntire(rawBody)
            if (voiceMatch != null) {
                agent = voiceMatch.groupValues[1]
                rawBody = voiceMatch.groupValues[2].trim()
            }

            val (cleanText, rawWords) = extractEnhancedLrcWords(rawBody, offsetMs)
            val body = cleanText.trim()
            if (body.isEmpty() && background.isNullOrEmpty()) continue

            for (match in timeMatches) {
                val ts = (parseTimeGroups(
                    match.groupValues[1],
                    match.groupValues[2],
                    match.groupValues[3]
                ) - offsetMs).coerceAtLeast(0L)
                val lineWords = if (rawWords.isNotEmpty()) {
                    rawWords.mapIndexed { idx, w ->
                        val nextStart = rawWords.getOrNull(idx + 1)?.first
                        val resolvedEnd = w.second.takeIf { it > w.first }
                            ?: nextStart?.takeIf { it > w.first }
                            ?: (w.first + 450L)
                        LyricsWord(
                            startTimeMs = w.first,
                            endTimeMs = resolvedEnd,
                            startOffset = w.third.first.coerceIn(0, body.length),
                            endOffset = w.third.second.coerceIn(0, body.length)
                        )
                    }.filter { it.endOffset > it.startOffset }
                } else {
                    emptyList()
                }
                val endTs = lineWords.maxOfOrNull { it.endTimeMs } ?: ts
                parsed.add(
                    LyricsLine(
                        timestamp = ts,
                        agent = agent,
                        text = body.ifEmpty { background.orEmpty() },
                        background = background,
                        endTimestamp = endTs,
                        words = lineWords
                    )
                )
            }
        }

        if (parsed.isEmpty()) return Lyrics.Empty
        return Lyrics(parsed.sortedBy { it.timestamp })
    }

    private fun extractEnhancedLrcWords(
        rawBody: String,
        offsetMs: Long
    ): Pair<String, List<Triple<Long, Long, Pair<Int, Int>>>> {
        val matches = inlineWordTagRegex.findAll(rawBody).toList()
        if (matches.isEmpty()) {
            return rawBody to emptyList()
        }

        val textBuilder = StringBuilder()
        val rawWords = mutableListOf<Triple<Long, Long, Pair<Int, Int>>>()
        var cursor = 0

        if (matches.first().range.first > 0) {
            textBuilder.append(rawBody.substring(0, matches.first().range.first))
            cursor = matches.first().range.first
        }

        for (i in matches.indices) {
            val tag = matches[i]
            val startTagTs = (parseTimeGroups(
                tag.groupValues[1],
                tag.groupValues[2],
                tag.groupValues[3]
            ) - offsetMs).coerceAtLeast(0L)

            val segStart = tag.range.last + 1
            val segEnd = matches.getOrNull(i + 1)?.range?.first ?: rawBody.length
            cursor = segEnd
            if (segStart >= segEnd) continue

            val segment = rawBody.substring(segStart, segEnd)
            val endTagTs = matches.getOrNull(i + 1)?.let { next ->
                (parseTimeGroups(
                    next.groupValues[1],
                    next.groupValues[2],
                    next.groupValues[3]
                ) - offsetMs).coerceAtLeast(startTagTs)
            } ?: 0L

            val leadingTrim = segment.indexOfFirst { !it.isWhitespace() }
            if (leadingTrim < 0) {
                textBuilder.append(segment)
                continue
            }
            textBuilder.append(segment.substring(0, leadingTrim))
            val trimmedSeg = segment.substring(leadingTrim)
            val trailingTrim = trimmedSeg.indexOfLast { !it.isWhitespace() } + 1
            val wordCore = trimmedSeg.substring(0, trailingTrim)
            val startOffset = textBuilder.length
            textBuilder.append(wordCore)
            val endOffset = textBuilder.length
            textBuilder.append(trimmedSeg.substring(trailingTrim))

            if (endOffset > startOffset) {
                rawWords.add(Triple(startTagTs, endTagTs, startOffset to endOffset))
            }
        }

        if (cursor < rawBody.length) {
            textBuilder.append(rawBody.substring(cursor))
        }

        return textBuilder.toString() to rawWords
    }

    private data class MutableWordToken(
        val startTimeMs: Long,
        val endTimeMs: Long,
        val startOffset: Int,
        val endOffset: Int,
        val isBg: Boolean
    )

    fun parseTtml(raw: String): Lyrics {
        val sanitized = raw.replace(Regex("&(?!#?[a-zA-Z0-9]+;)"), "&amp;")
        return try {
            val factory = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = true
            }
            val builder = factory.newDocumentBuilder()
            val document = builder.parse(InputSource(StringReader(sanitized)))
            val out = mutableListOf<LyricsLine>()
            val paragraphs = document.getElementsByTagNameNS("*", "p")
                .let { if (it.length > 0) it else document.getElementsByTagName("p") }
            for (i in 0 until paragraphs.length) {
                val pNode = paragraphs.item(i) as? Element ?: continue
                val pBeginMs = parseTtmlTimestamp(pNode.getAttribute("begin").ifEmpty { null })
                val pEndAttr = pNode.getAttribute("end").ifEmpty { null }
                val pEndMs = if (pEndAttr != null) parseTtmlTimestamp(pEndAttr) else pBeginMs
                val pAgent = pNode.getAttributeNS("http://www.w3.org/ns/ttml#metadata", "agent")
                    .ifEmpty { pNode.getAttribute("ttm:agent") }
                    .ifEmpty { null }

                val pText = StringBuilder()
                val wordTokens = mutableListOf<MutableWordToken>()
                collectTtmlParagraphChildren(
                    parent = pNode,
                    pBeginMs = pBeginMs,
                    parentBg = false,
                    pText = pText,
                    wordTokens = wordTokens
                )
                buildTtmlLinesForParagraph(
                    pBeginMs = pBeginMs,
                    pEndMs = pEndMs,
                    pAgent = pAgent,
                    rawText = pText.toString(),
                    tokens = wordTokens,
                    out = out
                )
            }
            if (out.isEmpty()) Lyrics.Empty else Lyrics(out.sortedBy { it.timestamp })
        } catch (_: Exception) {
            Lyrics.Empty
        }
    }

    private fun collectTtmlParagraphChildren(
        parent: Node,
        pBeginMs: Long,
        parentBg: Boolean,
        pText: StringBuilder,
        wordTokens: MutableList<MutableWordToken>
    ) {
        val children = parent.childNodes
        for (i in 0 until children.length) {
            val child = children.item(i)
            when (child.nodeType) {
                Node.TEXT_NODE, Node.CDATA_SECTION_NODE -> {
                    val chunk = child.nodeValue.orEmpty()
                    if (chunk.isNotEmpty()) {
                        val normalized = chunk.replace(Regex("""[\r\n\t]+"""), " ")
                        if (normalized == " ") {
                            if (pText.isNotEmpty() && !pText.last().isWhitespace()) {
                                pText.append(' ')
                            }
                        } else {
                            pText.append(normalized)
                        }
                    }
                }

                Node.ELEMENT_NODE -> {
                    val el = child as Element
                    val localName = el.localName ?: el.nodeName.substringAfter(':')
                    if (localName == "br") {
                        pText.append('\n')
                    } else if (localName == "span") {
                        val role = el.getAttributeNS("http://www.w3.org/ns/ttml#metadata", "role")
                            .ifEmpty { el.getAttribute("ttm:role") }
                        val isBg = parentBg || role == "x-bg"
                        val beginAttr = el.getAttribute("begin").ifEmpty { null }
                        val endAttr = el.getAttribute("end").ifEmpty { null }
                        val sBegin = if (beginAttr != null) parseTtmlTimestamp(beginAttr) else pBeginMs
                        val sEnd = if (endAttr != null) parseTtmlTimestamp(endAttr) else sBegin
                        val startOffset = pText.length
                        val tokensBefore = wordTokens.size
                        collectTtmlParagraphChildren(el, sBegin, isBg, pText, wordTokens)
                        val endOffset = pText.length
                        if (wordTokens.size == tokensBefore && endOffset > startOffset) {
                            wordTokens.add(
                                MutableWordToken(
                                    startTimeMs = sBegin,
                                    endTimeMs = sEnd.coerceAtLeast(sBegin),
                                    startOffset = startOffset,
                                    endOffset = endOffset,
                                    isBg = isBg
                                )
                            )
                        }
                    } else {
                        collectTtmlParagraphChildren(el, pBeginMs, parentBg, pText, wordTokens)
                    }
                }
            }
        }
    }

    private fun buildTtmlLinesForParagraph(
        pBeginMs: Long,
        pEndMs: Long,
        pAgent: String?,
        rawText: String,
        tokens: List<MutableWordToken>,
        out: MutableList<LyricsLine>
    ) {
        val mainTokens = tokens.filter { !it.isBg }
        val bgTokens = tokens.filter { it.isBg }

        if (mainTokens.isNotEmpty() && bgTokens.isNotEmpty()) {
            val mainSlice = extractTokenSlice(
                rawText = rawText,
                tokens = mainTokens,
                fallbackBegin = pBeginMs,
                fallbackEnd = pEndMs,
                stripBgParens = false
            )
            val bgSlice = extractTokenSlice(
                rawText = rawText,
                tokens = bgTokens,
                fallbackBegin = bgTokens.minOf { it.startTimeMs },
                fallbackEnd = bgTokens.maxOf { it.endTimeMs },
                stripBgParens = true
            )
            if (mainSlice != null) {
                out.add(
                    LyricsLine(
                        timestamp = mainSlice.startMs,
                        agent = pAgent,
                        text = mainSlice.text,
                        background = bgSlice?.text,
                        endTimestamp = maxOf(mainSlice.endMs, bgSlice?.endMs ?: mainSlice.endMs),
                        words = mainSlice.words,
                        backgroundTimestamp = bgSlice?.startMs ?: mainSlice.startMs,
                        backgroundEndTimestamp = bgSlice?.endMs ?: mainSlice.endMs,
                        backgroundWords = bgSlice?.words ?: emptyList()
                    )
                )
            } else if (bgSlice != null) {
                out.add(
                    LyricsLine(
                        timestamp = bgSlice.startMs,
                        agent = "bg",
                        text = bgSlice.text,
                        background = null,
                        endTimestamp = bgSlice.endMs,
                        words = bgSlice.words
                    )
                )
            }
            return
        }

        val fullTrimmed = trimWithOffsetShift(rawText)
        if (fullTrimmed.first.isEmpty()) return
        val shift = fullTrimmed.second
        val lineText = fullTrimmed.first
        val isAllBg = tokens.isNotEmpty() && bgTokens.size == tokens.size
        val mappedWords = tokens.mapNotNull { token ->
            val s = (token.startOffset - shift).coerceIn(0, lineText.length)
            val e = (token.endOffset - shift).coerceIn(0, lineText.length)
            if (e > s) {
                LyricsWord(token.startTimeMs, token.endTimeMs.coerceAtLeast(token.startTimeMs), s, e)
            } else {
                null
            }
        }
        val finalText: String
        val finalWords: List<LyricsWord>
        if (isAllBg && lineText.startsWith("(") && lineText.endsWith(")") && lineText.length > 2) {
            finalText = lineText.substring(1, lineText.length - 1).trim()
            val innerShift = lineText.indexOfFirst { it != '(' && !it.isWhitespace() }.coerceAtLeast(1)
            finalWords = mappedWords.mapNotNull { w ->
                val s = (w.startOffset - innerShift).coerceIn(0, finalText.length)
                val e = (w.endOffset - innerShift).coerceIn(0, finalText.length)
                if (e > s) w.copy(startOffset = s, endOffset = e) else null
            }
        } else {
            finalText = lineText
            finalWords = mappedWords
        }
        if (finalText.isNotEmpty()) {
            val resolvedEnd = finalWords.maxOfOrNull { it.endTimeMs } ?: pEndMs.coerceAtLeast(pBeginMs)
            val standaloneBg = isAllBg && out.isNotEmpty() && out.last().background == null
            if (standaloneBg) {
                val prev = out.removeAt(out.lastIndex)
                out.add(
                    prev.copy(
                        background = finalText,
                        endTimestamp = maxOf(prev.endTimestamp, resolvedEnd),
                        backgroundTimestamp = pBeginMs,
                        backgroundEndTimestamp = resolvedEnd,
                        backgroundWords = finalWords
                    )
                )
            } else {
                out.add(
                    LyricsLine(
                        timestamp = pBeginMs,
                        agent = if (isAllBg) "bg" else pAgent,
                        text = finalText,
                        background = null,
                        endTimestamp = resolvedEnd,
                        words = finalWords
                    )
                )
            }
        }
    }

    private data class TokenSliceResult(
        val text: String,
        val startMs: Long,
        val endMs: Long,
        val words: List<LyricsWord>
    )

    private fun extractTokenSlice(
        rawText: String,
        tokens: List<MutableWordToken>,
        fallbackBegin: Long,
        fallbackEnd: Long,
        stripBgParens: Boolean
    ): TokenSliceResult? {
        if (tokens.isEmpty()) return null
        val sb = StringBuilder()
        val outWords = mutableListOf<LyricsWord>()
        var prevOrigEnd = tokens.first().startOffset

        for (i in tokens.indices) {
            val t = tokens[i]
            val sOrig = t.startOffset.coerceIn(0, rawText.length)
            val eOrig = t.endOffset.coerceIn(sOrig, rawText.length)
            if (eOrig <= sOrig) continue

            if (i > 0 && sOrig > prevOrigEnd) {
                val gap = rawText.substring(prevOrigEnd, sOrig)
                if (gap.any { it.isWhitespace() }) {
                    sb.append(' ')
                }
            }

            var chunk = rawText.substring(sOrig, eOrig)
            if (stripBgParens) {
                if (i == 0 && chunk.startsWith("(")) {
                    chunk = chunk.substring(1)
                }
                if (i == tokens.lastIndex && chunk.endsWith(")")) {
                    chunk = chunk.substring(0, chunk.length - 1)
                }
            }
            if (chunk.isNotEmpty()) {
                val wStart = sb.length
                sb.append(chunk)
                val wEnd = sb.length
                outWords.add(LyricsWord(t.startTimeMs, t.endTimeMs.coerceAtLeast(t.startTimeMs), wStart, wEnd))
            }
            prevOrigEnd = eOrig
        }

        val finalText = sb.toString().trim()
        if (finalText.isEmpty()) return null
        val leadShift = sb.indexOfFirst { !it.isWhitespace() }.coerceAtLeast(0)
        val adjustedWords = outWords.mapNotNull { w ->
            val s = (w.startOffset - leadShift).coerceIn(0, finalText.length)
            val e = (w.endOffset - leadShift).coerceIn(0, finalText.length)
            if (e > s) w.copy(startOffset = s, endOffset = e) else null
        }
        val startMs = tokens.minOfOrNull { it.startTimeMs } ?: fallbackBegin
        val endMs = tokens.maxOfOrNull { it.endTimeMs } ?: fallbackEnd.coerceAtLeast(startMs)
        return TokenSliceResult(finalText, startMs, endMs, adjustedWords)
    }

    private fun trimWithOffsetShift(raw: String): Pair<String, Int> {
        val leading = raw.indexOfFirst { !it.isWhitespace() }
        if (leading < 0) return "" to 0
        val trailing = raw.indexOfLast { !it.isWhitespace() } + 1
        return raw.substring(leading, trailing) to leading
    }

    fun parseMusixmatchRichSync(rawJson: String): Lyrics {
        if (rawJson.isBlank()) return Lyrics.Empty
        return try {
            val arr = JSONArray(rawJson)
            val out = mutableListOf<LyricsLine>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val tsMs = (obj.optDouble("ts", 0.0) * 1000.0).roundToLong().coerceAtLeast(0L)
                val teMs = (obj.optDouble("te", 0.0) * 1000.0).roundToLong().coerceAtLeast(tsMs)
                val tokensArr = obj.optJSONArray("l")
                if (tokensArr == null || tokensArr.length() == 0) {
                    val x = obj.optString("x").trim()
                    if (x.isNotEmpty()) {
                        out.add(LyricsLine(tsMs, null, x, null, teMs))
                    }
                    continue
                }

                val sb = StringBuilder()
                val rawWords = mutableListOf<LyricsWord>()
                for (j in 0 until tokensArr.length()) {
                    val tok = tokensArr.optJSONObject(j) ?: continue
                    val chunk = tok.optString("c")
                    if (chunk.isEmpty()) continue
                    val startOffset = sb.length
                    sb.append(chunk)
                    val endOffset = sb.length
                    if (chunk.isBlank()) continue

                    val offsetSec = tok.optDouble("o", 0.0)
                    val wordStartMs = (tsMs + (offsetSec * 1000.0).roundToLong()).coerceAtLeast(tsMs)
                    val nextOffsetSec = tokensArr.optJSONObject(j + 1)?.optDouble("o", -1.0) ?: -1.0
                    val rawWordEndMs = if (nextOffsetSec >= offsetSec) {
                        tsMs + (nextOffsetSec * 1000.0).roundToLong()
                    } else {
                        teMs
                    }
                    val wordEndMs = rawWordEndMs.coerceAtLeast(wordStartMs + 80L)
                    rawWords.add(LyricsWord(wordStartMs, wordEndMs, startOffset, endOffset))
                }

                val rawText = sb.toString()
                val trimmed = trimWithOffsetShift(rawText)
                val lineText = trimmed.first
                if (lineText.isEmpty()) continue
                val shift = trimmed.second
                val words = rawWords.mapNotNull { w ->
                    val s = (w.startOffset - shift).coerceIn(0, lineText.length)
                    val e = (w.endOffset - shift).coerceIn(0, lineText.length)
                    if (e > s) w.copy(startOffset = s, endOffset = e) else null
                }

                val splitBg = splitTrailingBackground(lineText, words)
                if (splitBg != null) {
                    out.add(splitBg.copy(timestamp = tsMs, endTimestamp = maxOf(teMs, splitBg.endTimestamp)))
                } else {
                    val lineEnd = words.maxOfOrNull { it.endTimeMs } ?: teMs
                    out.add(
                        LyricsLine(
                            timestamp = tsMs,
                            agent = null,
                            text = lineText,
                            background = null,
                            endTimestamp = maxOf(teMs, lineEnd),
                            words = words
                        )
                    )
                }
            }
            if (out.isEmpty()) Lyrics.Empty else Lyrics(out.sortedBy { it.timestamp })
        } catch (_: Exception) {
            Lyrics.Empty
        }
    }

    fun parseMusixmatchSubtitles(rawJson: String): Lyrics {
        if (rawJson.isBlank()) return Lyrics.Empty
        return try {
            val arr = JSONArray(rawJson)
            val out = mutableListOf<LyricsLine>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val text = obj.optString("text").trim()
                if (text.isEmpty()) continue
                val timeObj = obj.optJSONObject("time") ?: continue
                val totalSec = timeObj.optDouble("total", -1.0)
                if (totalSec < 0.0) continue
                val tsMs = (totalSec * 1000.0).roundToLong()
                out.add(LyricsLine(tsMs, null, text, null, tsMs))
            }
            if (out.isEmpty()) Lyrics.Empty else Lyrics(out.sortedBy { it.timestamp })
        } catch (_: Exception) {
            Lyrics.Empty
        }
    }

    /**
     * Parses NetEase Cloud Music YRC word-by-word lyrics:
     * `[lineStartMs,lineDurMs](wordStartMs,wordDurMs,0)word(wordStartMs,wordDurMs,0)word…`
     * JSON metadata lines (`{"t":…,"c":[…]}`) are skipped.
     */
    fun parseNeteaseYrc(raw: String): Lyrics {
        if (raw.isBlank()) return Lyrics.Empty
        val out = mutableListOf<LyricsLine>()
        for (rawLine in raw.lines()) {
            val line = rawLine.trim()
            val header = yrcLineHeaderRegex.find(line) ?: continue
            val lineStart = header.groupValues[1].toLongOrNull() ?: continue
            val lineDur = header.groupValues[2].toLongOrNull() ?: 0L
            val lineEnd = lineStart + lineDur.coerceAtLeast(0L)
            val body = line.substring(header.range.last + 1)

            val tokens = yrcWordRegex.findAll(body).toList()
            val sb = StringBuilder()
            val rawWords = mutableListOf<LyricsWord>()
            if (tokens.isEmpty()) {
                sb.append(body)
            } else {
                for (tok in tokens) {
                    val wordStart = tok.groupValues[1].toLongOrNull() ?: continue
                    val wordDur = tok.groupValues[2].toLongOrNull() ?: 0L
                    val chunk = tok.groupValues[3]
                    if (chunk.isEmpty()) continue
                    val chunkStart = sb.length
                    sb.append(chunk)
                    if (chunk.isBlank()) continue
                    // Chunks carry their separating spaces ("been "); keep word ranges on the glyphs only.
                    val leadingWs = chunk.length - chunk.trimStart().length
                    val trailingWs = chunk.length - chunk.trimEnd().length
                    val wordEnd = (wordStart + wordDur).coerceAtLeast(wordStart + 80L)
                    rawWords.add(
                        LyricsWord(wordStart, wordEnd, chunkStart + leadingWs, sb.length - trailingWs)
                    )
                }
            }

            val (lineText, shift) = trimWithOffsetShift(sb.toString())
            if (lineText.isEmpty()) continue
            val words = rawWords.mapNotNull { w ->
                val s = (w.startOffset - shift).coerceIn(0, lineText.length)
                val e = (w.endOffset - shift).coerceIn(0, lineText.length)
                if (e > s) w.copy(startOffset = s, endOffset = e) else null
            }

            val splitBg = splitTrailingBackground(lineText, words)
            if (splitBg != null) {
                out.add(splitBg.copy(timestamp = lineStart, endTimestamp = maxOf(lineEnd, splitBg.endTimestamp)))
            } else {
                val wordsEnd = words.maxOfOrNull { it.endTimeMs } ?: lineEnd
                out.add(
                    LyricsLine(
                        timestamp = lineStart,
                        agent = null,
                        text = lineText,
                        background = null,
                        endTimestamp = maxOf(lineEnd, wordsEnd),
                        words = words
                    )
                )
            }
        }
        return if (out.isEmpty()) Lyrics.Empty else Lyrics(out.sortedBy { it.timestamp })
    }

    /**
     * Parses a LyricsPlus (KPoe) `/v2/lyrics/get` response. Each line carries a `syllabus` of
     * `{time, duration, text, isBackground}` in milliseconds; syllable text keeps its trailing
     * space, and background syllables keep their surrounding parentheses. Lines without a
     * syllabus (`type: "Line"`) become line-synced entries.
     */
    fun parseLyricsPlus(rawJson: String): Lyrics {
        if (rawJson.isBlank()) return Lyrics.Empty
        return try {
            val root = JSONObject(rawJson)
            if (root.optString("type").equals("None", ignoreCase = true)) return Lyrics.Empty
            val arr = root.optJSONArray("lyrics") ?: return Lyrics.Empty
            val out = mutableListOf<LyricsLine>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val lineStart = obj.optLong("time", 0L).coerceAtLeast(0L)
                val lineEnd = lineStart + obj.optLong("duration", 0L).coerceAtLeast(0L)
                val agent = obj.optJSONObject("element")?.optString("singer")?.ifBlank { null }

                val syllables = mutableListOf<LyricsPlusSyllable>()
                val syllabus = obj.optJSONArray("syllabus")
                for (j in 0 until (syllabus?.length() ?: 0)) {
                    val s = syllabus?.optJSONObject(j) ?: continue
                    val text = s.optString("text")
                    if (text.isEmpty()) continue
                    val start = s.optLong("time", lineStart).coerceAtLeast(0L)
                    syllables += LyricsPlusSyllable(
                        startMs = start,
                        endMs = (start + s.optLong("duration", 0L)).coerceAtLeast(start),
                        text = text,
                        isBg = s.optBoolean("isBackground", false)
                    )
                }

                if (syllables.isEmpty()) {
                    val text = obj.optString("text").trim()
                    if (text.isNotEmpty()) out.add(LyricsLine(lineStart, agent, text, null, lineEnd))
                    continue
                }

                val main = buildSyllableSlice(syllables.filter { !it.isBg }, stripParens = false)
                val bg = buildSyllableSlice(syllables.filter { it.isBg }, stripParens = true)
                when {
                    main != null -> {
                        val line = LyricsLine(
                            timestamp = lineStart,
                            agent = agent,
                            text = main.text,
                            background = bg?.text,
                            endTimestamp = maxOf(lineEnd, main.endMs, bg?.endMs ?: 0L),
                            words = main.words,
                            backgroundTimestamp = bg?.startMs ?: lineStart,
                            backgroundEndTimestamp = bg?.endMs ?: lineEnd,
                            backgroundWords = bg?.words ?: emptyList()
                        )
                        // Sources without isBackground flags (Deezer, QQ) inline backing vocals
                        // as a trailing "(…)": show them as the smaller background row instead.
                        val split = if (bg == null) splitTrailingBackground(main.text, main.words) else null
                        out.add(
                            if (split != null) {
                                split.copy(
                                    timestamp = line.timestamp,
                                    agent = agent,
                                    endTimestamp = maxOf(line.endTimestamp, split.endTimestamp)
                                )
                            } else {
                                line
                            }
                        )
                    }

                    bg != null && out.isNotEmpty() && out.last().background == null -> {
                        val prev = out.removeAt(out.lastIndex)
                        out.add(
                            prev.copy(
                                background = bg.text,
                                endTimestamp = maxOf(prev.endTimestamp, bg.endMs),
                                backgroundTimestamp = bg.startMs,
                                backgroundEndTimestamp = bg.endMs,
                                backgroundWords = bg.words
                            )
                        )
                    }

                    bg != null -> out.add(
                        LyricsLine(
                            timestamp = bg.startMs,
                            agent = "bg",
                            text = bg.text,
                            background = null,
                            endTimestamp = maxOf(lineEnd, bg.endMs),
                            words = bg.words
                        )
                    )
                }
            }
            if (out.isEmpty()) Lyrics.Empty else Lyrics(out.sortedBy { it.timestamp })
        } catch (_: Exception) {
            Lyrics.Empty
        }
    }

    private data class LyricsPlusSyllable(
        val startMs: Long,
        val endMs: Long,
        val text: String,
        val isBg: Boolean
    )

    /** Joins syllables into one line of text, keeping each word range on its glyphs only. */
    private fun buildSyllableSlice(
        syllables: List<LyricsPlusSyllable>,
        stripParens: Boolean
    ): TokenSliceResult? {
        if (syllables.isEmpty()) return null
        val sb = StringBuilder()
        val rawWords = mutableListOf<LyricsWord>()
        for ((idx, syl) in syllables.withIndex()) {
            var chunk = syl.text
            if (stripParens && idx == 0) chunk = chunk.trimStart().removePrefix("(")
            if (stripParens && idx == syllables.lastIndex) chunk = chunk.trimEnd().removeSuffix(")")
            if (chunk.isEmpty()) continue
            val chunkStart = sb.length
            sb.append(chunk)
            if (chunk.isBlank()) continue
            val leadingWs = chunk.length - chunk.trimStart().length
            val trailingWs = chunk.length - chunk.trimEnd().length
            rawWords.add(LyricsWord(syl.startMs, syl.endMs, chunkStart + leadingWs, sb.length - trailingWs))
        }
        val (text, shift) = trimWithOffsetShift(sb.toString())
        if (text.isEmpty()) return null
        val words = rawWords.mapNotNull { w ->
            val s = (w.startOffset - shift).coerceIn(0, text.length)
            val e = (w.endOffset - shift).coerceIn(0, text.length)
            if (e > s) w.copy(startOffset = s, endOffset = e) else null
        }
        return TokenSliceResult(
            text = text,
            startMs = syllables.minOf { it.startMs },
            endMs = syllables.maxOf { it.endMs },
            words = words
        )
    }

    /**
     * Splits trailing backing vocals, one or more "(…)" groups at the end of the line, into the
     * background row. Several groups ("…back (it was our wedding day) (we were getting ready)")
     * are joined with a space.
     */
    internal fun splitTrailingBackground(lineText: String, words: List<LyricsWord>): LyricsLine? {
        if (!lineText.endsWith(")")) return null
        // Walk back over the run of trailing groups.
        var openIdx = -1
        var end = lineText.length
        while (end > 0 && lineText[end - 1] == ')') {
            val open = lineText.lastIndexOf('(', end - 1)
            if (open < 0 || lineText.indexOf(')', open).let { it in open until end - 1 }) break // unbalanced
            openIdx = open
            end = open
            while (end > 0 && lineText[end - 1].isWhitespace()) end--
        }
        if (openIdx <= 1) return null
        val mainPart = lineText.substring(0, openIdx).trimEnd()
        if (mainPart.isEmpty()) return null

        // Background text without the parentheses (whitespace collapsed); map every kept
        // character back so word offsets follow.
        val bgBuilder = StringBuilder()
        val map = IntArray(lineText.length + 1) { -1 }
        for (i in openIdx until lineText.length) {
            val c = lineText[i]
            map[i] = bgBuilder.length
            if (c == '(' || c == ')') continue
            if (c.isWhitespace()) {
                if (bgBuilder.isNotEmpty() && bgBuilder.last() != ' ') bgBuilder.append(' ')
                continue
            }
            bgBuilder.append(c)
        }
        map[lineText.length] = bgBuilder.length
        val bgRaw = bgBuilder.toString().trimEnd()
        if (bgRaw.isEmpty()) return null

        val mainWords = words.filter { it.endOffset <= mainPart.length }
        val bgWords = words.mapNotNull { w ->
            if (w.startOffset < openIdx) return@mapNotNull null
            val s = map[w.startOffset.coerceIn(0, lineText.length)].coerceIn(0, bgRaw.length)
            var e = map[w.endOffset.coerceIn(0, lineText.length)].coerceIn(0, bgRaw.length)
            // Word ranges ending on a ")" stop before it.
            while (e > s && bgRaw[e - 1] == ' ') e--
            if (e > s) w.copy(startOffset = s, endOffset = e) else null
        }
        val bgFormatted = bgRaw.replaceFirstChar { ch ->
            if (ch.isLowerCase()) ch.titlecase() else ch.toString()
        }
        val bgStart = bgWords.minOfOrNull { it.startTimeMs } ?: mainWords.lastOrNull()?.endTimeMs ?: 0L
        val bgEnd = bgWords.maxOfOrNull { it.endTimeMs } ?: bgStart
        return LyricsLine(
            timestamp = mainWords.firstOrNull()?.startTimeMs ?: bgStart,
            agent = null,
            text = mainPart,
            background = bgFormatted,
            endTimestamp = bgEnd,
            words = mainWords,
            backgroundTimestamp = bgStart,
            backgroundEndTimestamp = bgEnd,
            backgroundWords = bgWords
        )
    }

    private fun parsePlain(raw: String): Lyrics {
        val nonEmpty = raw.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (nonEmpty.isEmpty()) return Lyrics.Empty
        return Lyrics(
            nonEmpty.mapIndexed { index, text ->
                LyricsLine(
                    timestamp = index * 4000L,
                    agent = null,
                    text = text,
                    background = null
                )
            }
        )
    }

    private fun parseTimeGroups(minStr: String, secStr: String, fracStr: String): Long {
        val minutes = minStr.toLongOrNull() ?: 0L
        val seconds = secStr.toLongOrNull() ?: 0L
        val millis = when (fracStr.length) {
            0 -> 0L
            1 -> (fracStr.toLongOrNull() ?: 0L) * 100L
            2 -> (fracStr.toLongOrNull() ?: 0L) * 10L
            else -> fracStr.take(3).toLongOrNull() ?: 0L
        }
        return minutes * 60_000L + seconds * 1_000L + millis
    }

    private fun parseTtmlTimestamp(raw: String?): Long {
        if (raw.isNullOrBlank()) return 0L
        val value = raw.trim()
        if (value.endsWith("ms")) {
            return value.dropLast(2).toDoubleOrNull()?.roundToLong() ?: 0L
        }
        if (value.endsWith("s")) {
            return ((value.dropLast(1).toDoubleOrNull() ?: 0.0) * 1000.0).roundToLong()
        }
        val parts = value.split(":")
        return when (parts.size) {
            3 -> {
                val h = parts[0].toDoubleOrNull() ?: 0.0
                val m = parts[1].toDoubleOrNull() ?: 0.0
                val s = parts[2].toDoubleOrNull() ?: 0.0
                ((h * 3600.0 + m * 60.0 + s) * 1000.0).roundToLong()
            }
            2 -> {
                val m = parts[0].toDoubleOrNull() ?: 0.0
                val s = parts[1].toDoubleOrNull() ?: 0.0
                ((m * 60.0 + s) * 1000.0).roundToLong()
            }
            1 -> ((parts[0].toDoubleOrNull() ?: 0.0) * 1000.0).roundToLong()
            else -> 0L
        }
    }
}
