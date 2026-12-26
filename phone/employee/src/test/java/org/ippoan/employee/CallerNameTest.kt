package org.ippoan.employee

import android.media.AudioManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CallerNameTest {
    private val a = Contact("甲 太郎", null, null, listOf("09000000001", "08000000009"))
    private val b = Contact("乙", null, null, listOf("08000000002"))
    private val c = Contact("丙", null, null, listOf("08000000002"))

    @Test
    fun numbersAreAligned() {
        for (number in listOf("09000000001", "+819000000001", "+81 90-0000-0001", "+81 090-0000-0001")) {
            assertEquals(number, "09000000001", CallerNameService.localNumber(number))
        }
        assertEquals("0300000000", CallerNameService.localNumber("03-0000-0000"))
    }

    @Test
    fun findsTheOnlyOwner() {
        val all = listOf(a, b, c)
        assertEquals(a, CallerNameService.findCaller(all, "+819000000001"))
        assertEquals(a, CallerNameService.findCaller(all, "08000000009"))
        // 2 人が同じ番号・知らない番号・番号の一部
        for (number in listOf("08000000002", "07000000000", "0001", "")) {
            assertNull(number, CallerNameService.findCaller(all, number))
        }
    }

    @Test
    fun bandClosesWhenRingingEnds() {
        // 鳴り始める前は、まだ「ふつう」のまま
        assertFalse(CallerBand.isOver(AudioManager.MODE_NORMAL, rang = false))
        assertFalse(CallerBand.isOver(AudioManager.MODE_RINGTONE, rang = true))
        assertTrue(CallerBand.isOver(AudioManager.MODE_NORMAL, rang = true))
        assertTrue(CallerBand.isOver(AudioManager.MODE_IN_CALL, rang = false))
    }
}
