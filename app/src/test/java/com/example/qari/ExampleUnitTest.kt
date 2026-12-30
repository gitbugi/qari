package com.example.qari

import org.junit.Test

import org.junit.Assert.*

/**
 * Example local unit test, which will execute on the development machine (host).
 *
 * See [testing documentation](http://d.android.com/tools/testing).
 */
class ExampleUnitTest {
    @Test
    fun addition_isCorrect() {
        assertEquals(4, 2 + 2)
    }

    @Test
    fun normalizePlaybackSpeed_clampsAndRoundsToTenthSteps() {
        assertEquals(0.5f, normalizePlaybackSpeed(0.1f), 0.001f)
        assertEquals(0.5f, normalizePlaybackSpeed(0.5f), 0.001f)
        assertEquals(1.0f, normalizePlaybackSpeed(1.0f), 0.001f)
        assertEquals(1.1f, normalizePlaybackSpeed(1.12f), 0.001f)
        assertEquals(1.4f, normalizePlaybackSpeed(1.4f), 0.001f)
        assertEquals(1.9f, normalizePlaybackSpeed(1.9f), 0.001f)
        assertEquals(3.0f, normalizePlaybackSpeed(3.0f), 0.001f)
        assertEquals(3.0f, normalizePlaybackSpeed(5.0f), 0.001f)
    }
}