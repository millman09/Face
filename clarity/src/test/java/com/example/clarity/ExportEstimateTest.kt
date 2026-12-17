package com.example.clarity

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ExportEstimateTest {

    @Test
    fun timeLeft_followsThePaceSoFar() {
        // 10% took 60 s, so 90% takes 540 s more.
        assertEquals(540L, estimateSecondsLeft(60.0, 10))
        assertEquals(10L, estimateSecondsLeft(30.0, 75))
    }

    @Test
    fun timeLeft_waitsForEnoughProgress() {
        assertNull(estimateSecondsLeft(600.0, 1))
        assertNull(estimateSecondsLeft(4.0, 50))
        assertEquals(5L, estimateSecondsLeft(5.0, 50))
    }

    @Test
    fun timeLeft_noneWhenDone() {
        assertNull(estimateSecondsLeft(100.0, 100))
    }
}
