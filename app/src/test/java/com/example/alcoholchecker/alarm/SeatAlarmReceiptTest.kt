package com.example.alcoholchecker.alarm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SeatAlarmReceiptTest {
    private val receipt = SeatAlarmReceipt("d", SeatAlarmReceipts.RECEIVED, "high", elapsedAt = 1_000, boot = 7)

    @Test
    fun `出来事からの経過を返す`() {
        assertEquals(0L, receipt.elapsed(1_000, 7))
        assertEquals(35_000L, receipt.elapsed(36_000, 7))
    }

    @Test
    fun `再起動をまたいだ知らせは捨てる`() {
        assertNull(receipt.elapsed(36_000, 8))
    }

    @Test
    fun `24 時間を超えた知らせは捨てる`() {
        val day = 24 * 60 * 60_000L
        assertEquals(day, receipt.elapsed(1_000 + day, 7))
        assertNull(receipt.elapsed(1_001 + day, 7))
    }
}
