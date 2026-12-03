package com.depthware.lwp.diffuse.util

import com.depthware.lwp.diffuse.ui.lyrics.Lyrics
import com.depthware.lwp.diffuse.ui.lyrics.LyricsLine
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Collections
import java.util.Locale
import kotlin.math.abs

data class LyricsLookupResult(
    val lyrics: Lyrics,
    val isSynced: Boolean,
    val hasWordTiming: Boolean = false,
    val provider: LyricsProvider? = null
)

enum class LyricsProvider(val key: String, val displayName: String) {
    LYRICSPLUS("lyricsplus", "Lyrics+"),
    LRCLIB("lrclib", "LRCLIB"),
    NETEASE("netease", "NetEase"),
    QQMUSIC("qqmusic", "QQ Music");

    companion object {
        val DEFAULT = LYRICSPLUS

        fun fromKey(key: String?): LyricsProvider =
            entries.firstOrNull { it.key == key } ?: DEFAULT
    }
}

object LyricsRepository {

    private val middotSuffixNoise = Regex("""\s*[·•]\s+.*$""")
    private val parenNoise = Regex("""\s*[\(\[].*?[\)\]]""")
    private val featNoise = Regex("""\s+(feat\.?|ft\.?)\s+.*$""", RegexOption.IGNORE_CASE)
    private val nonWord = Regex("""[^\p{L}\p{N}\s]+""")
    private val multiSpace = Regex("""\s+""")
    private val creditLine = Regex(
        """^(作词|作曲|编曲|制作人|监制|混音|母带|录音|和声|吉他|贝斯|鼓|弦乐|词|曲|编|""" +
            """lyrics|lyricist|lyrics by|words by|written by|composed by|composer|composition|""" +
            """music by|produced by|producer|arranged by|arranger|mixed by|mastered by|recorded by)""" +
            """\s*[:：]""",
        RegexOption.IGNORE_CASE
    )
    private val numericEntity = Regex("""&#(\d+);""")
    /**
     * LyricsPlus parses QQ Music credit lines ("混音工程：杨大纬") as voice tags, so the role lands
     * in metadata.agents and the person's name becomes a lyric line. Matches such role names.
     */
    private val creditRole = Regex(
        """(词|曲|编|录音|混音|母带|和声|合声|吉他|贝斯|鼓|弦|键盘|钢琴|制作|监制|策划|统筹|企划|出品|发行|版权|配唱|人声|""" +
            """lyricist|lyrics by|composer|composed|arranger|arranged|producer|produced|mixed|mixing|mastered|mastering|recorded|recording|engineer)""",
        RegexOption.IGNORE_CASE
    )
    /** "Pepa:", "All:", "Pepa/Félix/Dolores：" — a singer name on a line of its own. */
    private val speakerLabel = Regex("""^[^:：]{1,40}[:：]$""")

    private const val UA_DEFAULT = "DiffuseAndroid/1.3"
    private const val UA_BROWSER =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36"
    private const val NETEASE_REFERER = "https://music.163.com/"
    private const val QQ_REFERER = "https://y.qq.com/portal/player.html"
    private const val MAX_DURATION_DIFF_MS = 20_000L
    private const val MAX_CANDIDATES = 3

    /**
     * Public LyricsPlus (https://github.com/ibratabian17/LyricsPlus) instances, tried in order.
     * Same list YouLyPlus ships; binimum's is first because it is the one that reliably answers.
     */
    private val LYRICSPLUS_SERVERS = listOf(
        "https://lyricsplus.binimum.org",
        "https://lyricsplus.prjktla.my.id",
        "https://lyricsplus.prjktla.workers.dev"
    )
    /** LyricsPlus queries several upstream sources live on a cache miss, so give it longer. */
    private const val LYRICSPLUS_READ_TIMEOUT_MS = 12_000
    /** Index of the LyricsPlus server that answered last; later lookups start there. */
    @Volatile
    private var lyricsPlusServerIndex = 0

    /** Sources that can return word-by-word timing (LyricsPlus syllables, NetEase yrc). */
    private val WORD_TIMED_PROVIDERS = listOf(LyricsProvider.LYRICSPLUS, LyricsProvider.NETEASE)

    private const val MAX_CACHE_ENTRIES = 64
    private val cache: MutableMap<String, LyricsLookupResult> = Collections.synchronizedMap(
        object : LinkedHashMap<String, LyricsLookupResult>(MAX_CACHE_ENTRIES, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, LyricsLookupResult>?): Boolean =
                size > MAX_CACHE_ENTRIES
        }
    )

    private val emptyResult = LyricsLookupResult(Lyrics.Empty, false, false)

    /**
     * Looks up lyrics with [preferred] first. Word-by-word timing wins over everything: if
     * the preferred source has none, providers that can supply it are tried next. Otherwise
     * the first synced result in provider order wins, then the first plain-text one.
     */
    fun fetchLyrics(
        title: String,
        artist: String,
        album: String,
        durationMs: Long,
        preferred: LyricsProvider = LyricsProvider.DEFAULT
    ): LyricsLookupResult {
        val cleanTitle = cleanTrackText(title)
        val cleanArtist = cleanTrackText(stripSourceSuffix(artist))
        val cleanAlbum = cleanTrackText(album)
        if (cleanTitle.isEmpty()) return emptyResult

        val key = "${preferred.key}|${normalizeKey(cleanArtist)}|${normalizeKey(cleanTitle)}"
        cache[key]?.let { return it }

        val fetched = HashMap<LyricsProvider, LyricsLookupResult?>()
        fun lookup(provider: LyricsProvider): LyricsLookupResult? {
            if (fetched.containsKey(provider)) return fetched[provider]
            val result = try {
                fetchFrom(provider, cleanTitle, cleanArtist, cleanAlbum, durationMs)
            } catch (_: Exception) {
                null
            }?.takeIf { it.lyrics.lyrics.isNotEmpty() }
            fetched[provider] = result
            return result
        }

        val order = listOf(preferred) + LyricsProvider.entries.filter { it != preferred }
        val first = lookup(preferred)
        val final = if (first?.hasWordTiming == true) {
            first
        } else {
            WORD_TIMED_PROVIDERS.filter { it != preferred }
                .firstNotNullOfOrNull { p -> lookup(p)?.takeIf { it.hasWordTiming } }
                ?: order.firstNotNullOfOrNull { p -> lookup(p)?.takeIf { it.isSynced } }
                ?: order.firstNotNullOfOrNull { p -> lookup(p) }
                ?: emptyResult
        }
        if (final.lyrics.lyrics.isNotEmpty()) {
            cache[key] = final
        }
        return final
    }

    private fun fetchFrom(
        provider: LyricsProvider,
        title: String,
        artist: String,
        album: String,
        durationMs: Long
    ): LyricsLookupResult? {
        val result = when (provider) {
            LyricsProvider.LYRICSPLUS -> fetchFromLyricsPlus(title, artist, album, durationMs)
            LyricsProvider.LRCLIB -> fetchFromLrcLib(title, artist, album, durationMs)
            LyricsProvider.NETEASE -> fetchFromNetease(title, artist, durationMs)
            LyricsProvider.QQMUSIC -> fetchFromQqMusic(title, artist, durationMs)
        }
        return result?.copy(provider = provider)
    }

    // region LyricsPlus

    private fun fetchFromLyricsPlus(
        title: String,
        artist: String,
        album: String,
        durationMs: Long
    ): LyricsLookupResult? {
        // The API needs both title and artist (or an ISRC, which we don't have).
        if (artist.isEmpty()) return null
        val params = buildString {
            append("title=").append(urlEncode(title))
            append("&artist=").append(urlEncode(artist))
            if (album.isNotEmpty()) append("&album=").append(urlEncode(album))
            if (durationMs > 1000L) {
                append("&duration=").append(String.format(Locale.ROOT, "%.3f", durationMs / 1000.0))
            }
        }
        // Start with the server that answered last time.
        val startIndex = lyricsPlusServerIndex
        for (attempt in LYRICSPLUS_SERVERS.indices) {
            val index = (startIndex + attempt) % LYRICSPLUS_SERVERS.size
            val (code, body) = httpGet(
                "${LYRICSPLUS_SERVERS[index]}/v2/lyrics/get?$params",
                readTimeoutMs = LYRICSPLUS_READ_TIMEOUT_MS
            )
            // A JSON 404 is a real "not found" from a working instance; other mirrors share
            // the same upstream sources, so don't ask them again. Anything else (502, a
            // Cloudflare error page, a timeout) means this instance is down: try the next.
            if (code == 404 && body?.trimStart()?.startsWith("{") == true) {
                lyricsPlusServerIndex = index
                return null
            }
            if (code !in 200..299 || body.isNullOrBlank()) continue
            lyricsPlusServerIndex = index
            val parsed = cleanLyricsPlus(LyricsParser.parseLyricsPlus(body), body, title)
            if (parsed.lyrics.isEmpty()) return null
            return LyricsLookupResult(parsed, isSynced = true, hasWordTiming = parsed.hasWordTiming())
        }
        return null
    }

    private class AgentInfo(val name: String, val isGroup: Boolean)

    /**
     * Drops QQ Music credit lines LyricsPlus misreads as singer tags, speaker labels and title
     * headers, and clears group agents ("All", Apple's v1000) so they get no duet side.
     */
    internal fun cleanLyricsPlus(lyrics: Lyrics, rawJson: String, title: String): Lyrics {
        if (lyrics.lyrics.isEmpty()) return lyrics
        val agents = readLyricsPlusAgents(rawJson)
        val cleaned = cleanLyrics(Lyrics(dropLeadingCreditAgents(lyrics.lyrics, agents)), title)
        return Lyrics(cleaned.lyrics.map { line ->
            val agent = line.agent
            if (agent != null && agents[agent.lowercase(Locale.ROOT)]?.isGroup == true) line.copy(agent = null) else line
        })
    }

    /** Maps agent alias ("v1", lowercased) to its name and type from `metadata.agents`. */
    private fun readLyricsPlusAgents(rawJson: String): Map<String, AgentInfo> {
        val map = HashMap<String, AgentInfo>()
        val agents = try {
            JSONObject(rawJson).optJSONObject("metadata")?.optJSONObject("agents")
        } catch (_: Exception) {
            null
        } ?: return map
        for (key in agents.keys()) {
            val obj = agents.optJSONObject(key) ?: continue
            val alias = obj.optString("alias").ifBlank { key }
            map[alias.lowercase(Locale.ROOT)] = AgentInfo(
                name = obj.optString("name"),
                isGroup = obj.optString("type").equals("group", ignoreCase = true) ||
                    alias.equals("v1000", ignoreCase = true)
            )
        }
        return map
    }

    /**
     * Drops the leading lines that each introduce a new agent whose name is a credit role
     * (see [creditRole]). Stops at the first line that is real lyrics; a title header without
     * an agent before or between the credits is left for [cleanLyrics].
     */
    private fun dropLeadingCreditAgents(
        lines: List<LyricsLine>,
        agents: Map<String, AgentInfo>
    ): List<LyricsLine> {
        if (agents.isEmpty()) return lines
        val seen = HashSet<String>()
        val drop = HashSet<Int>()
        for ((i, line) in lines.withIndex()) {
            val agent = line.agent?.lowercase(Locale.ROOT)
            if (agent == null) {
                if (i < 3) continue
                break
            }
            val info = agents[agent]
            if (agent in seen || info == null || !creditRole.containsMatchIn(info.name)) break
            seen += agent
            drop += i
        }
        if (drop.isEmpty()) return lines
        return lines.filterIndexed { i, _ -> i !in drop }
    }

    // endregion

    // region LRCLIB

    private fun fetchFromLrcLib(
        title: String,
        artist: String,
        album: String,
        durationMs: Long
    ): LyricsLookupResult? {
        if (artist.isNotEmpty()) {
            val params = buildString {
                append("track_name=").append(urlEncode(title))
                append("&artist_name=").append(urlEncode(artist))
                if (album.isNotEmpty()) {
                    append("&album_name=").append(urlEncode(album))
                }
                if (durationMs > 1000L) {
                    append("&duration=").append(durationMs / 1000L)
                }
            }
            val directJson = httpGetString("https://lrclib.net/api/get?$params")
            if (!directJson.isNullOrBlank()) {
                extractFromLrcLibObject(JSONObject(directJson))?.let { return it }
            }
        }

        val searchQuery = if (artist.isNotEmpty()) {
            "track_name=${urlEncode(title)}&artist_name=${urlEncode(artist)}"
        } else {
            "q=${urlEncode(title)}"
        }
        val searchJson = httpGetString("https://lrclib.net/api/search?$searchQuery")
        if (!searchJson.isNullOrBlank()) {
            val array = JSONArray(searchJson)
            var fallbackPlain: LyricsLookupResult? = null
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                if (!isCandidateMatch(artist, title, obj.optString("artistName"), obj.optString("trackName"))) {
                    continue
                }
                val parsed = extractFromLrcLibObject(obj) ?: continue
                if (parsed.isSynced) return parsed
                if (fallbackPlain == null) fallbackPlain = parsed
            }
            if (fallbackPlain != null) return fallbackPlain
        }

        return null
    }

    private fun extractFromLrcLibObject(obj: JSONObject): LyricsLookupResult? {
        val synced = obj.optString("syncedLyrics")
        if (synced.isNotBlank() && synced != "null") {
            val parsed = LyricsParser.parseLrc(synced)
            if (parsed.lyrics.isNotEmpty()) {
                return LyricsLookupResult(parsed, isSynced = true, hasWordTiming = parsed.hasWordTiming())
            }
        }
        val plain = obj.optString("plainLyrics")
        if (plain.isNotBlank() && plain != "null") {
            val parsed = LyricsParser.parse(plain)
            if (parsed.lyrics.isNotEmpty()) {
                return LyricsLookupResult(parsed, isSynced = false, hasWordTiming = false)
            }
        }
        return null
    }

    // endregion

    // region NetEase Cloud Music

    private fun fetchFromNetease(title: String, artist: String, durationMs: Long): LyricsLookupResult? {
        val term = if (artist.isEmpty()) title else "$title $artist"
        val json = httpGetString(
            "https://music.163.com/api/search/get?s=${urlEncode(term)}&type=1&limit=10&offset=0",
            UA_BROWSER,
            NETEASE_REFERER
        ) ?: return null
        val songs = JSONObject(json).optJSONObject("result")?.optJSONArray("songs") ?: return null

        val candidates = mutableListOf<Candidate>()
        for (i in 0 until songs.length()) {
            val song = songs.optJSONObject(i) ?: continue
            val artists = song.optJSONArray("artists")
            val artistNames = (0 until (artists?.length() ?: 0))
                .mapNotNull { artists?.optJSONObject(it)?.optString("name") }
            candidates += Candidate(
                id = song.optLong("id").toString(),
                title = song.optString("name"),
                artists = artistNames,
                durationMs = song.optLong("duration", 0L)
            )
        }

        for (cand in rankCandidates(candidates, title, artist, durationMs)) {
            val lyricJson = httpGetString(
                "https://music.163.com/api/song/lyric/v1?id=${cand.id}" +
                    "&cp=false&lv=-1&kv=-1&tv=-1&rv=-1&yv=-1&ytv=-1&yrv=-1",
                UA_BROWSER,
                NETEASE_REFERER
            ) ?: continue
            val obj = JSONObject(lyricJson)

            val yrc = obj.optJSONObject("yrc")?.optString("lyric")
            if (!yrc.isNullOrBlank()) {
                val parsed = cleanLyrics(LyricsParser.parseNeteaseYrc(yrc), title)
                if (parsed.lyrics.isNotEmpty()) {
                    return LyricsLookupResult(parsed, isSynced = true, hasWordTiming = parsed.hasWordTiming())
                }
            }

            val lrc = obj.optJSONObject("lrc")?.optString("lyric")
            if (!lrc.isNullOrBlank()) {
                val parsed = cleanLyrics(LyricsParser.parse(lrc), title)
                if (parsed.lyrics.isNotEmpty()) {
                    val synced = LyricsParser.parseLrc(lrc).lyrics.isNotEmpty()
                    return LyricsLookupResult(parsed, isSynced = synced, hasWordTiming = false)
                }
            }
        }
        return null
    }

    // endregion

    // region QQ Music

    private fun fetchFromQqMusic(title: String, artist: String, durationMs: Long): LyricsLookupResult? {
        val term = if (artist.isEmpty()) title else "$title $artist"
        val json = httpGetString(
            "https://c.y.qq.com/soso/fcgi-bin/client_search_cp" +
                "?w=${urlEncode(term)}&format=json&p=1&n=10&cr=1&new_json=1",
            UA_BROWSER,
            QQ_REFERER
        ) ?: return null
        val list = JSONObject(json).optJSONObject("data")
            ?.optJSONObject("song")
            ?.optJSONArray("list") ?: return null

        val candidates = mutableListOf<Candidate>()
        for (i in 0 until list.length()) {
            val song = list.optJSONObject(i) ?: continue
            val mid = song.optString("mid")
            if (mid.isBlank()) continue
            val singers = song.optJSONArray("singer")
            val singerNames = (0 until (singers?.length() ?: 0))
                .mapNotNull { singers?.optJSONObject(it)?.optString("name") }
            candidates += Candidate(
                id = mid,
                title = song.optString("name"),
                artists = singerNames,
                durationMs = song.optLong("interval", 0L) * 1000L,
                fullTitle = song.optString("title")
            )
        }

        for (cand in rankCandidates(candidates, title, artist, durationMs)) {
            val lyricJson = httpGetString(
                "https://c.y.qq.com/lyric/fcgi-bin/fcg_query_lyric_new.fcg" +
                    "?songmid=${urlEncode(cand.id)}&format=json&nobase64=1&g_tk=5381" +
                    "&inCharset=utf8&outCharset=utf-8&platform=yqq.json&needNewCode=0",
                UA_BROWSER,
                QQ_REFERER
            ) ?: continue
            val obj = JSONObject(lyricJson)
            if (obj.optInt("code", -1) != 0) continue
            val raw = decodeHtmlEntities(obj.optString("lyric"))
            if (raw.isBlank()) continue
            val parsed = cleanLyrics(LyricsParser.parse(raw), title)
            if (parsed.lyrics.isEmpty()) continue
            val synced = LyricsParser.parseLrc(raw).lyrics.isNotEmpty()
            return LyricsLookupResult(parsed, isSynced = synced, hasWordTiming = parsed.hasWordTiming())
        }
        return null
    }

    // endregion

    // region Candidate matching

    private data class Candidate(
        val id: String,
        val title: String,
        val artists: List<String>,
        val durationMs: Long,
        val fullTitle: String = title
    )

    private fun rankCandidates(
        candidates: List<Candidate>,
        title: String,
        artist: String,
        durationMs: Long
    ): List<Candidate> {
        val expTitle = normalizeKey(title)
        return candidates
            .filter { cand ->
                isCandidateMatch(artist, title, cand.artists.joinToString(" "), cand.title)
            }
            .mapNotNull { cand ->
                val durDiff = if (durationMs > 1000L && cand.durationMs > 1000L) {
                    abs(durationMs - cand.durationMs)
                } else {
                    0L
                }
                if (durDiff > MAX_DURATION_DIFF_MS) return@mapNotNull null
                val exactTitle = normalizeKey(cleanTrackText(cand.title)) == expTitle
                val variantPenalty = if (normalizeKey(cand.fullTitle) != normalizeKey(cand.title)) 2_000L else 0L
                val score = durDiff + variantPenalty + (if (exactTitle) 0L else 5_000L)
                cand to score
            }
            .sortedBy { it.second }
            .take(MAX_CANDIDATES)
            .map { it.first }
    }

    private fun isCandidateMatch(
        expectedArtist: String,
        expectedTitle: String,
        candArtist: String,
        candTitle: String
    ): Boolean {
        val expTitle = normalizeKey(cleanTrackText(expectedTitle))
        val gotTitle = normalizeKey(cleanTrackText(candTitle))
        if (expTitle.isEmpty() || gotTitle.isEmpty()) return false
        if (!gotTitle.contains(expTitle) && !expTitle.contains(gotTitle)) return false

        val expArtist = normalizeKey(cleanTrackText(expectedArtist))
        if (expArtist.isEmpty()) return true
        val gotArtist = normalizeKey(cleanTrackText(candArtist))
        return gotArtist.isNotEmpty() && (gotArtist.contains(expArtist) || expArtist.contains(gotArtist))
    }

    // endregion

    // region Cleanup helpers

    /**
     * Drops credit lines ("作词 : …", "Composed by：…"), speaker labels ("Pepa/Félix/Dolores：")
     * and a leading "Title - Artist" or "Title (From …)" header line that NetEase and QQ Music
     * prepend to their lyrics.
     */
    internal fun cleanLyrics(lyrics: Lyrics, title: String): Lyrics {
        if (lyrics.lyrics.isEmpty()) return lyrics
        val normTitle = normalizeKey(title)
        val kept = mutableListOf<LyricsLine>()
        for ((index, line) in lyrics.lyrics.withIndex()) {
            val text = line.text.trim()
            if (creditLine.containsMatchIn(text)) continue
            if (isSpeakerLabel(text)) continue
            if (kept.isEmpty() && index < 3 && isTitleHeader(text, title, normTitle)) continue
            kept += line
        }
        if (kept.isEmpty()) return Lyrics.Empty
        if (kept.size == 1 && kept[0].text.contains("纯音乐")) return Lyrics.Empty
        return Lyrics(kept)
    }

    private fun isSpeakerLabel(text: String): Boolean {
        if (!speakerLabel.matches(text)) return false
        if (text.endsWith("：") || text.contains('/')) return true
        return text.split(' ').count { it.isNotEmpty() } <= 2
    }

    private fun isTitleHeader(text: String, title: String, normTitle: String): Boolean {
        if (normTitle.isEmpty()) return false
        if (text.contains(" - ") && normalizeKey(text).startsWith(normTitle)) return true
        // "We Don't Talk About Bruno (From "Encanto"/Soundtrack Version)"
        if (title.isEmpty() || !text.startsWith(title, ignoreCase = true)) return false
        val rest = text.substring(title.length).trimStart()
        return rest.startsWith("(") || rest.startsWith("（") || rest.startsWith("-")
    }

    private fun decodeHtmlEntities(text: String): String {
        if (!text.contains('&')) return text
        val decoded = numericEntity.replace(text) { m ->
            m.groupValues[1].toIntOrNull()?.let { String(Character.toChars(it)) } ?: m.value
        }
        return decoded
            .replace("&apos;", "'")
            .replace("&quot;", "\"")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
    }

    private fun Lyrics.hasWordTiming(): Boolean =
        lyrics.any { it.words.isNotEmpty() || it.backgroundWords.isNotEmpty() }

    private fun httpGetString(
        urlStr: String,
        userAgent: String = UA_DEFAULT,
        referer: String? = null
    ): String? {
        val (code, body) = httpGet(urlStr, userAgent, referer)
        return if (code in 200..299) body else null
    }

    /** Returns the HTTP status (-1 on network failure) and the body, error bodies included. */
    private fun httpGet(
        urlStr: String,
        userAgent: String = UA_DEFAULT,
        referer: String? = null,
        readTimeoutMs: Int = 7000
    ): Pair<Int, String?> {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = 5000
                readTimeout = readTimeoutMs
                requestMethod = "GET"
                setRequestProperty("User-Agent", userAgent)
                if (referer != null) setRequestProperty("Referer", referer)
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                var read: Int
                while (input.read(buf).also { read = it } != -1) {
                    out.write(buf, 0, read)
                }
                out.toString("UTF-8")
            }
            code to body
        } catch (_: Exception) {
            -1 to null
        } finally {
            conn?.disconnect()
        }
    }

    private fun stripSourceSuffix(text: String): String =
        middotSuffixNoise.replace(text, "").trim()

    private fun cleanTrackText(text: String): String {
        var s = parenNoise.replace(text, "")
        s = featNoise.replace(s, "")
        return s.trim()
    }

    private fun normalizeKey(text: String): String {
        val lower = nonWord.replace(text.lowercase(Locale.ROOT), " ")
        return multiSpace.replace(lower, " ").trim()
    }

    private fun urlEncode(value: String): String = URLEncoder.encode(value, "UTF-8")

    // endregion
}
