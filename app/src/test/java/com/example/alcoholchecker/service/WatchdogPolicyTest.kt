package com.example.alcoholchecker.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WatchdogPolicyTest {
    private fun kill(
        elapsed: Long = 60_001,
        hasScreen: Boolean = false,
        canReopen: Boolean = false,
        ringing: Boolean = false,
    ) = WatchdogPolicy.shouldKill(elapsed, hasScreen, canReopen, ringing)

    @Test
    fun `画面が無く、開き直せもしない携帯では落とさない`() {
        assertFalse(kill())
    }

    @Test
    fun `開き直せる端末は、画面が無くても落とす`() {
        assertTrue(kill(canReopen = true))
        assertTrue(kill(canReopen = true, hasScreen = true))
    }

    @Test
    fun `画面が在るのに応答しなければ、開き直せない携帯でも落とす`() {
        assertTrue(kill(hasScreen = true))
    }

    @Test
    fun `警報か着信が鳴っている間は、どの端末でも落とさない`() {
        assertFalse(kill(hasScreen = true, ringing = true))
        assertFalse(kill(canReopen = true, ringing = true))
    }

    @Test
    fun `60 秒までは落とさない`() {
        assertFalse(kill(elapsed = 60_000, hasScreen = true, canReopen = true))
    }
}
