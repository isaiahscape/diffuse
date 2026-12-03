package com.depthware.lwp.diffuse.util

import com.depthware.lwp.diffuse.ui.lyrics.LyricsWord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricsParserTest {

    @Test
    fun parsesSyncedLrcWithOffsetMultiTimestampsAndEnhancedWords() {
        val raw = """
            [ar:Artist]
            [offset:500]
            [00:10.00][00:25.50]Line one
            [00:15.250]v2: <00:15.25>Line <00:15.80>two [bg:Echo]
        """.trimIndent()

        val result = LyricsParser.parseLrc(raw)
        assertEquals(3, result.lyrics.size)
        assertEquals(9_500L, result.lyrics[0].timestamp)
        assertEquals("Line one", result.lyrics[0].text)
        assertEquals(14_750L, result.lyrics[1].timestamp)
        assertEquals("v2", result.lyrics[1].agent)
        assertEquals("Line two", result.lyrics[1].text)
        assertEquals("Echo", result.lyrics[1].background)
        assertEquals(false, result.lyrics[1].isMain)
        assertEquals(2, result.lyrics[1].words.size)
        assertEquals(14_750L, result.lyrics[1].words[0].startTimeMs)
        assertEquals(15_300L, result.lyrics[1].words[0].endTimeMs)
        assertEquals("Line", result.lyrics[1].text.substring(result.lyrics[1].words[0].startOffset, result.lyrics[1].words[0].endOffset))
        assertEquals("two", result.lyrics[1].text.substring(result.lyrics[1].words[1].startOffset, result.lyrics[1].words[1].endOffset))
        assertEquals(25_000L, result.lyrics[2].timestamp)
        assertTrue(result.lyrics[0].isMain)
    }

    @Test
    fun parsesAppleMusicTtmlWordToWordAndBackgroundVocals() {
        val ttml = """
            <tt xmlns="http://www.w3.org/ns/ttml" xmlns:itunes="http://music.apple.com/lyric-ttml-internal" xmlns:ttm="http://www.w3.org/ns/ttml#metadata" itunes:timing="Word">
              <head><metadata><ttm:agent type="person" xml:id="v1"><ttm:name type="full">Vocal 1</ttm:name></ttm:agent></metadata></head>
              <body>
                <div>
                  <p begin="27.395" end="28.960" ttm:agent="v1"><span begin="27.395" end="27.549">I</span> <span begin="27.549" end="27.740">been</span> <span begin="27.740" end="28.077">e</span><span begin="28.077" end="28.960">nough</span></p>
                  <p begin="2:24.800" end="2:26.452" ttm:agent="v1"><span ttm:role="x-bg" begin="2:24.800" end="2:26.452"><span begin="2:24.800" end="2:25.148">(Hey</span> <span begin="2:25.148" end="2:26.452">now)</span></span> <span begin="2:25.620" end="2:26.452">Call</span></p>
                </div>
              </body>
            </tt>
        """.trimIndent()

        val result = LyricsParser.parseTtml(ttml)
        assertEquals(2, result.lyrics.size)
        val first = result.lyrics[0]
        assertEquals(27_395L, first.timestamp)
        assertEquals("I been enough", first.text)
        assertEquals(4, first.words.size)
        assertEquals("e", first.text.substring(first.words[2].startOffset, first.words[2].endOffset))
        assertEquals("nough", first.text.substring(first.words[3].startOffset, first.words[3].endOffset))
        val second = result.lyrics[1]
        assertEquals("Hey now", second.background)
        assertEquals(2, second.backgroundWords.size)
        assertEquals(144_800L, second.backgroundTimestamp)
        assertEquals("Call", second.text)
        assertEquals(145_620L, second.timestamp)
    }

    @Test
    fun parsesMusixmatchRichSyncWordToWordAndSubtitles() {
        val richJson = """
            [
              {
                "ts": 10.6,
                "te": 13.14,
                "l": [
                  {"c": "I", "o": 0},
                  {"c": " ", "o": 0.559},
                  {"c": "was", "o": 1.784}
                ],
                "x": "I was"
              },
              {
                "ts": 14.0,
                "te": 16.2,
                "l": [
                  {"c": "Obsessed", "o": 0},
                  {"c": " ", "o": 0.6},
                  {"c": "(so", "o": 0.8},
                  {"c": " ", "o": 1.0},
                  {"c": "obsessed)", "o": 1.2}
                ],
                "x": "Obsessed (so obsessed)"
              }
            ]
        """.trimIndent()

        val rich = LyricsParser.parseMusixmatchRichSync(richJson)
        assertEquals(2, rich.lyrics.size)
        val first = rich.lyrics[0]
        assertEquals(10_600L, first.timestamp)
        assertEquals("I was", first.text)
        assertEquals(2, first.words.size)
        assertEquals("I", first.text.substring(first.words[0].startOffset, first.words[0].endOffset))
        assertEquals(11_159L, first.words[0].endTimeMs)
        assertEquals("was", first.text.substring(first.words[1].startOffset, first.words[1].endOffset))

        val second = rich.lyrics[1]
        assertEquals("Obsessed", second.text)
        assertEquals("So obsessed", second.background)
        assertEquals(2, second.backgroundWords.size)

        val mxmSubs = """[{"text":"Line A","time":{"total":5.25}},{"text":"","time":{"total":8.0}}]"""
        val subs = LyricsParser.parseMusixmatchSubtitles(mxmSubs)
        assertEquals(1, subs.lyrics.size)
        assertEquals(5_250L, subs.lyrics[0].timestamp)
        assertEquals("Line A", subs.lyrics[0].text)
    }

    @Test
    fun parsesPlainLyricsFallback() {
        val raw = "First line\n\nSecond line"
        val result = LyricsParser.parse(raw)
        assertEquals(2, result.lyrics.size)
        assertEquals(0L, result.lyrics[0].timestamp)
        assertEquals(4_000L, result.lyrics[1].timestamp)
        assertEquals("Second line", result.lyrics[1].text)
    }

    @Test
    fun parsesNeteaseYrcWordTimingAndSkipsMetadata() {
        val raw = listOf(
            "{\"t\":0,\"c\":[{\"tx\":\"作词: \"},{\"tx\":\"Someone\"}]}",
            "[27360,1290](27360,240,0)I've (27600,90,0)been (27690,360,0)tryna (28050,600,0)call",
            "[32820,2000](32820,540,0)Maybe (33360,400,0)(oh (33760,500,0)yeah)"
        ).joinToString("\n")

        val result = LyricsParser.parseNeteaseYrc(raw)
        assertEquals(2, result.lyrics.size)

        val first = result.lyrics[0]
        assertEquals(27_360L, first.timestamp)
        assertEquals("I've been tryna call", first.text)
        assertEquals(4, first.words.size)
        assertEquals(27_690L, first.words[2].startTimeMs)
        assertEquals("tryna", first.text.substring(first.words[2].startOffset, first.words[2].endOffset))
        assertEquals(28_650L, first.endTimestamp)

        val second = result.lyrics[1]
        assertEquals("Maybe", second.text)
        assertEquals("Oh yeah", second.background)
        assertEquals(2, second.backgroundWords.size)
    }

    @Test
    fun parsesLyricsPlusSyllablesAndBackgroundVocals() {
        val raw = """
            {"type":"Word","lyrics":[
              {"time":31498,"duration":1031,"text":"long enough","syllabus":[
                {"time":31498,"duration":341,"text":"long "},
                {"time":31839,"duration":157,"text":"e"},
                {"time":31996,"duration":533,"text":"nough"}],
               "element":{"key":"L2","singer":"v1"}},
              {"time":141228,"duration":2581,"text":"you know (Back to)","syllabus":[
                {"time":141228,"duration":217,"text":"you "},
                {"time":141445,"duration":816,"text":"know "},
                {"time":141720,"duration":434,"text":"(Back ","isBackground":true},
                {"time":142154,"duration":1655,"text":"to)","isBackground":true}],
               "element":{"key":"L27","singer":"v2"}},
              {"time":150000,"duration":2000,"text":"Line only","element":{}}
            ]}
        """.trimIndent()

        val result = LyricsParser.parseLyricsPlus(raw)
        assertEquals(3, result.lyrics.size)

        val first = result.lyrics[0]
        assertEquals(31_498L, first.timestamp)
        assertEquals("long enough", first.text)
        assertEquals("v1", first.agent)
        assertEquals(3, first.words.size)
        assertEquals("long", first.text.substring(first.words[0].startOffset, first.words[0].endOffset))
        assertEquals("nough", first.text.substring(first.words[2].startOffset, first.words[2].endOffset))
        assertEquals(32_529L, first.endTimestamp)

        val second = result.lyrics[1]
        assertEquals("you know", second.text)
        assertEquals("Back to", second.background)
        assertEquals(2, second.backgroundWords.size)
        assertEquals(141_720L, second.backgroundTimestamp)
        val bgWord = second.backgroundWords[1]
        assertEquals("to", second.background!!.substring(bgWord.startOffset, bgWord.endOffset))

        val third = result.lyrics[2]
        assertEquals("Line only", third.text)
        assertEquals(0, third.words.size)
        assertEquals(152_000L, third.endTimestamp)
    }

    @Test
    fun lyricsPlusTypeNoneIsEmpty() {
        assertEquals(0, LyricsParser.parseLyricsPlus("""{"type":"None","lyrics":[]}""").lyrics.size)
    }

    @Test
    fun cleanLyricsDropsCreditAndHeaderLines() {
        val raw = """
            [00:00.00]Blinding Lights - The Weeknd
            [00:01.75]Lyrics by：Max Martin
            [00:02.00]作曲 : Someone
            [00:14.07]Yeah
            [00:27.67]I've been tryna call
        """.trimIndent()

        val cleaned = LyricsRepository.cleanLyrics(LyricsParser.parseLrc(raw), "Blinding Lights")
        assertEquals(listOf("Yeah", "I've been tryna call"), cleaned.lyrics.map { it.text })
    }

    @Test
    fun cleanLyricsDropsSpeakerLabelsAndFromTitleHeaders() {
        val raw = """
            [00:00.00]We Don't Talk About Bruno (From "Encanto")
            [00:05.00]Pepa/Félix/Dolores：
            [00:06.00]We don't talk about Bruno, no, no, no
            [00:09.00]All:
            [00:10.00]Bruno
        """.trimIndent()

        val cleaned = LyricsRepository.cleanLyrics(LyricsParser.parseLrc(raw), "We Don't Talk About Bruno")
        assertEquals(listOf("We don't talk about Bruno, no, no, no", "Bruno"), cleaned.lyrics.map { it.text })
    }

    @Test
    fun splitsSeveralTrailingParenthesesIntoOneBackgroundRow() {
        val text = "Back (it was our wedding day) (we were getting ready)"
        val words = mutableListOf<LyricsWord>()
        var from = 0
        var t = 0L
        for (token in text.split(' ')) {
            val start = text.indexOf(token, from)
            words += LyricsWord(t, t + 100, start, start + token.length)
            from = start + token.length
            t += 100
        }

        val line = LyricsParser.splitTrailingBackground(text, words)!!
        assertEquals("Back", line.text)
        assertEquals("It was our wedding day we were getting ready", line.background)
        val bg = line.background!!
        assertEquals(
            listOf("it", "was", "our", "wedding", "day", "we", "were", "getting", "ready"),
            line.backgroundWords.map { bg.substring(it.startOffset, it.endOffset).lowercase() }
        )
    }

    @Test
    fun lyricsPlusDropsCreditAgentsClearsGroupsAndSplitsInlineBackground() {
        val json = """
            {"type":"Word","metadata":{"agents":{
              "v1":{"alias":"v1","name":"混音工程","type":"person"},
              "v2":{"alias":"v2","name":"Singer","type":"person"},
              "v1000":{"alias":"v1000","name":"All","type":"group"}}},
             "lyrics":[
              {"time":0,"duration":1000,"text":"杨大纬","element":{"singer":"v1"},
               "syllabus":[{"time":0,"duration":1000,"text":"杨大纬"}]},
              {"time":5000,"duration":2000,"text":"Hello there (hello)","element":{"singer":"v2"},
               "syllabus":[{"time":5000,"duration":500,"text":"Hello "},{"time":5500,"duration":500,"text":"there "},
                           {"time":6000,"duration":1000,"text":"(hello)"}]},
              {"time":8000,"duration":1000,"text":"Everyone","element":{"singer":"v1000"},
               "syllabus":[{"time":8000,"duration":1000,"text":"Everyone"}]}
             ]}
        """.trimIndent()

        val cleaned = LyricsRepository.cleanLyricsPlus(LyricsParser.parseLyricsPlus(json), json, "Some Song")
        assertEquals(listOf("Hello there", "Everyone"), cleaned.lyrics.map { it.text })
        assertEquals("Hello", cleaned.lyrics[0].background)
        assertEquals("v2", cleaned.lyrics[0].agent)
        assertEquals(null, cleaned.lyrics[1].agent)
    }
}
