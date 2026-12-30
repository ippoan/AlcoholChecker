package com.example.alcoholchecker.call

import org.junit.Assert.assertEquals
import org.junit.Test

class CallPolicyTest {
    @Test
    fun `警報が鳴っている間は、画面を開けても音の無い通知にする`() {
        assertEquals(CallPresentation.SILENT, CallPolicy.presentation(alarmRinging = true, canOpenDirectly = true))
        assertEquals(CallPresentation.SILENT, CallPolicy.presentation(alarmRinging = true, canOpenDirectly = false))
    }

    @Test
    fun `前に出ているときは直接開き、裏では全画面の通知にする`() {
        assertEquals(CallPresentation.DIRECT, CallPolicy.presentation(alarmRinging = false, canOpenDirectly = true))
        assertEquals(CallPresentation.FULL_SCREEN, CallPolicy.presentation(alarmRinging = false, canOpenDirectly = false))
    }

    @Test
    fun `終わったばかりの着信は、また届いても鳴らさない`() {
        val call = IncomingCall("r", "", isTest = false, until = 60_000)
        assertEquals(true, CallPolicy.isNew(null, 0))
        assertEquals(false, CallPolicy.isNew(call, 30_000))
        val rejected = call.copy(endedAt = 10_000)
        assertEquals(false, CallPolicy.isNew(rejected, 10_000 + CallPolicy.REMEMBER_MS - 1))
        assertEquals(true, CallPolicy.isNew(rejected, 10_000 + CallPolicy.REMEMBER_MS))
    }

    @Test
    fun `鳴っているのは、終わっておらず時間内のものだけ`() {
        val call = IncomingCall("r", "", isTest = false, until = 60_000)
        assertEquals(true, call.isRinging(59_999))
        assertEquals(false, call.isRinging(60_000))
        assertEquals(false, call.copy(endedAt = 1).isRinging(2))
    }

    @Test
    fun `繋ぎ直しは 5 秒から倍に伸び、5 分で止まる`() {
        val seconds = (1..8).map { CallPolicy.reconnectDelay(it) / 1000 }
        assertEquals(listOf(5L, 10L, 20L, 40L, 80L, 160L, 300L, 300L), seconds)
        assertEquals(300_000L, CallPolicy.reconnectDelay(10_000))
        assertEquals(5_000L, CallPolicy.reconnectDelay(0))
    }
}
