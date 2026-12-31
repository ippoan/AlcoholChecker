package com.example.alcoholchecker.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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

    private val call = IncomingCall("r", "", isTest = false, until = 60_000)

    private fun IncomingCall.isNewAfter(ms: Long, fromList: Boolean = false) =
        CallPolicy.isNew(this, endedAt + ms, fromList)

    @Test
    fun `出た・拒否した部屋は 5 分、不在と切れた部屋は 60 秒、送り直しを鳴らさない`() {
        assertTrue(CallPolicy.isNew(null, 0, fromList = false))
        for (reason in listOf(CallEnd.ANSWERED, CallEnd.ANSWERED_ELSEWHERE, CallEnd.REJECTED)) {
            assertFalse(call.ended(reason, 10_000).isNewAfter(299_999))
            assertTrue(call.ended(reason, 10_000).isNewAfter(300_000))
        }
        for (reason in listOf(CallEnd.MISSED, CallEnd.GONE)) {
            assertFalse(call.ended(reason, 10_000).isNewAfter(59_999))
            assertTrue(call.ended(reason, 10_000).isNewAfter(60_000))
        }
    }

    @Test
    fun `鳴っている間に同じ部屋が届いても、新しい着信にしない`() {
        assertFalse(CallPolicy.isNew(call, 30_000, fromList = false))
        assertFalse(CallPolicy.isNew(call, 30_000, fromList = true))
    }

    @Test
    fun `「試す」は、いま鳴っていなければ必ず鳴らす`() {
        val test = IncomingCall("r", "", isTest = true, until = 60_000)
        assertFalse(CallPolicy.isNew(test, 59_999, fromList = false))
        // プロセスが落ちて、終わりが記録されなかった
        assertTrue(CallPolicy.isNew(test, 60_000, fromList = false))
        for (reason in CallEnd.entries) assertTrue(test.ended(reason, 10_000).isNewAfter(0))
    }

    @Test
    fun `終わりが記録されなかった本物の着信は、不在と同じだけ待つ`() {
        assertFalse(CallPolicy.isNew(call, 60_000, fromList = false))
        assertFalse(CallPolicy.isNew(call, 119_999, fromList = false))
        assertTrue(CallPolicy.isNew(call, 120_000, fromList = false))
    }

    @Test
    fun `一覧から消えた部屋がまた一覧に現れたら、かけ直しとしてすぐ鳴らす`() {
        assertTrue(call.ended(CallEnd.GONE, 10_000).isNewAfter(1, fromList = true))
        assertFalse(call.ended(CallEnd.REJECTED, 10_000).isNewAfter(1, fromList = true))
    }

    @Test
    fun `一覧で見た部屋が消えたら切れたとみなし、見ていない部屋は変えない`() {
        assertEquals(call, CallPolicy.afterList(call, emptySet(), 5))
        val seen = CallPolicy.afterList(call, setOf("r"), 5)
        assertTrue(seen.seen)
        assertEquals(seen, CallPolicy.afterList(seen, setOf("r", "x"), 6))
        val gone = CallPolicy.afterList(seen, setOf("x"), 7)
        assertEquals(CallEnd.GONE to 7L, gone.end to gone.endedAt)
        // 時刻は最初に消えたときのまま
        assertEquals(gone, CallPolicy.afterList(gone, emptySet(), 9))
        // 拒否した部屋も、消えたと分かればかけ直しを待たせない
        assertEquals(CallEnd.GONE, CallPolicy.afterList(seen.ended(CallEnd.REJECTED, 6), emptySet(), 8).end)
    }

    private val waiting = IncomingCall("r", CallKind.IT_TENKO.detail, isTest = false, until = 60_000)
    private fun delivery(id: String, caller: String? = "釧路営業所 山田 太郎", roomId: String = "r") =
        CallDelivery(id, roomId, caller)

    @Test
    fun `後から届いた記録の id と氏名が付き、鳴り方は変わらない`() {
        val attached = waiting.withDelivery(delivery("d1"))
        assertEquals(waiting.copy(deliveryId = "d1", callerName = "釧路営業所 山田 太郎"), attached)
        // 同じものがもう一度届いても変わらない
        assertEquals(attached, attached.withDelivery(delivery("d1")))
    }

    @Test
    fun `id が既に在れば替えず、氏名だけ付ける`() {
        val known = waiting.copy(deliveryId = "d1")
        assertEquals(known.copy(callerName = "釧路営業所 山田 太郎"), known.withDelivery(delivery("d2")))
    }

    @Test
    fun `氏名が無ければ、今の文のまま`() {
        assertEquals(waiting.copy(deliveryId = "d1"), waiting.withDelivery(delivery("d1", caller = null)))
        val named = waiting.withDelivery(delivery("d1"))
        assertEquals(named, named.withDelivery(delivery("d1", caller = null)))
    }

    @Test
    fun `別の部屋の id と氏名は付けない`() {
        assertEquals(waiting, waiting.withDelivery(delivery("d1", roomId = "other")))
    }

    @Test
    fun `終わった後に届いても id と氏名が付き、結果は変わらない`() {
        val ended = waiting.ended(CallEnd.REJECTED, 10)
        assertEquals(
            ended.copy(deliveryId = "d1", callerName = "釧路営業所 山田 太郎"),
            ended.withDelivery(delivery("d1")),
        )
    }

    @Test
    fun `FCM から、記録の id と部屋と氏名を読む`() {
        val data = mapOf(
            "type" to "incoming_call", "delivery_id" to "d1", "delivery_room_id" to "r", "caller" to "釧路営業所 山田 太郎",
        )
        fun read(data: Map<String, String>) = CallDelivery.of(data)?.let { Triple(it.id, it.roomId, it.caller) }
        assertEquals(Triple("d1", "r", "釧路営業所 山田 太郎"), read(data))
        assertEquals(Triple("d1", "r", null), read(data - "caller"))
        assertEquals(Triple("d1", "r", null), read(data + ("caller" to " ")))
        // どの部屋の分か分からない氏名は使わない
        assertEquals(null, read(data - "delivery_room_id"))
        assertEquals(null, read(data - "delivery_id"))
        assertEquals(null, read(data + ("delivery_id" to "")))
        assertEquals(null, read(data + ("type" to "test")))
    }

    @Test
    fun `最初の結果は、後で部屋が消えても変わらない`() {
        val rejected = call.copy(seen = true).ended(CallEnd.REJECTED, 10)
        val gone = CallPolicy.afterList(rejected, emptySet(), 99)
        // 鳴らさない時間は「切れた」に替わる
        assertEquals(CallEnd.GONE to 99L, gone.end to gone.endedAt)
        assertEquals(CallEnd.REJECTED to 10L, gone.result to gone.resultAt)
        // 鳴っている間に消えたら「切れた」が最初の結果
        val hungUp = CallPolicy.afterList(call.copy(seen = true), emptySet(), 5)
        assertEquals(CallEnd.GONE to 5L, hungUp.result to hungUp.resultAt)
    }

    @Test
    fun `サーバーへ知らせる結果の名前`() {
        assertEquals("answered_elsewhere", CallEnd.ANSWERED_ELSEWHERE.event)
        assertEquals(
            setOf("answered", "answered_elsewhere", "rejected", "missed", "gone"),
            CallEnd.entries.map { it.event }.toSet(),
        )
    }

    @Test
    fun `鳴っているのは、終わっておらず時間内のものだけ`() {
        assertTrue(call.isRinging(59_999))
        assertFalse(call.isRinging(60_000))
        assertFalse(call.ended(CallEnd.ANSWERED, 1).isRinging(2))
    }

    @Test
    fun `繋ぎ直しは 5 秒から倍に伸び、5 分で止まる`() {
        val seconds = (1..8).map { CallPolicy.reconnectDelay(it) / 1000 }
        assertEquals(listOf(5L, 10L, 20L, 40L, 80L, 160L, 300L, 300L), seconds)
        assertEquals(300_000L, CallPolicy.reconnectDelay(10_000))
        assertEquals(5_000L, CallPolicy.reconnectDelay(0))
    }
}
