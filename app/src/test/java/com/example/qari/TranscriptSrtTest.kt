package com.example.qari

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TranscriptSrtTest {

    @Test
    fun fromSrt_parsesTimestampsWordsAndFuzzyMatches() {
        val srt = """
            1
            00:00:01,500 --> 00:00:04,000
            <i>بِسْمِ</i> اللَّهِ الرَّحْمَٰنِ

            2
            00:00:05,000 --> 00:00:08,200
            الحمد لله رب العالمين.
        """.trimIndent()

        val transcript = Transcript.fromSrt(srt)

        assertEquals(7, transcript.wordList.size)
        assertEquals("بِسْمِ", transcript.wordList[0])
        assertEquals("العالمين.", transcript.wordList[6])

        assertEquals(0, transcript.indexAt(1.5))
        assertEquals(3, transcript.indexAt(5.0))
        assertEquals(1.5, transcript.timeAt(0)!!, 0.01)
        assertEquals(5.0, transcript.timeAt(3)!!, 0.01)

        val section = transcript.section(4, sentenceCount = 2)
        assertTrue(section.contains("الحمد لله"))

        val fuzzyHits = transcript.matches(5, listOf("الرحمن"))
        assertTrue(fuzzyHits.isNotEmpty())
        assertTrue(fuzzyHits.first().contains("الر"))
    }
}
