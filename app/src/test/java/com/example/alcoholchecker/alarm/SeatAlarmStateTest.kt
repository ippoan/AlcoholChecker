package com.example.alcoholchecker.alarm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SeatAlarmStateTest {
    private val empty = SeatAlarmState()

    private fun SeatAlarmState.start(seatId: String, label: String, at: Long) =
        start(seatId, RingingSeat(label, at, 0))

    private fun SeatAlarmState.ids() = ringing.keys.toList()

    @Test
    fun `開始で鳴り、停止で止まる`() {
        val on = empty.start("a", "席A", 10)
        assertEquals(RingingSeat("席A", 10, 0), on.ringing["a"])
        assertTrue(on.stop("a", 11).ringing.isEmpty())
    }

    @Test
    fun `停止が先に届いたら、それ以前の開始を捨てる`() {
        val stopped = empty.stop("a", 20)
        assertTrue(stopped.start("a", "", 19).ringing.isEmpty())
        assertTrue(stopped.start("a", "", 20).ringing.isEmpty())
        assertEquals(listOf("a"), stopped.start("a", "", 21).ids())
    }

    @Test
    fun `古い停止は、後から始まった警報を止めない`() {
        assertEquals(listOf("a"), empty.start("a", "", 20).stop("a", 19).ids())
    }

    @Test
    fun `古い停止が後から届いても、覚えた時刻は戻らない`() {
        val s = empty.stop("a", 20).stop("a", 5)
        assertTrue(s.start("a", "", 15).ringing.isEmpty())
    }

    @Test
    fun `ほかの席の停止では止まらない`() {
        val s = empty.start("a", "", 10).start("b", "", 11).stop("b", 12)
        assertEquals(listOf("a"), s.ids())
    }

    @Test
    fun `全部の停止は、その時刻以前に始まったものだけを止める`() {
        val s = empty.start("a", "", 10).start("test", "", 20).start("b", "", 21).stop(SeatAlarmState.ALL, 20)
        assertEquals(listOf("b"), s.ids())
    }

    @Test
    fun `全部の停止より前の開始は、どの席でも捨てる`() {
        val s = empty.stop(SeatAlarmState.ALL, 20)
        assertTrue(s.start("a", "", 20).start("test", "", 5).ringing.isEmpty())
        assertEquals(listOf("a"), s.start("a", "", 21).ids())
    }

    @Test
    fun `携帯で止めた後、同じ時刻以前の開始は鳴らさず、次の故障は鳴らす`() {
        val s = empty.start("a", "", 10).start("b", "", 30).dismiss()
        assertTrue(s.ringing.isEmpty())
        assertTrue(s.start("a", "", 10).start("a", "", 9).ringing.isEmpty())
        // 止めたのは席ごと。ほかの席の時刻には引きずられない
        assertEquals(listOf("a"), s.start("a", "", 11).ids())
        assertEquals(listOf("c"), s.start("c", "", 5).ids())
    }

    @Test
    fun `同じ開始が二度届いても変わらず、新しい開始は時刻と名前を置き換える`() {
        val s = empty.start("a", "席A", 10)
        assertEquals(s, s.start("a", "別名", 10))
        assertEquals(s, s.start("a", "別名", 9))
        assertEquals(RingingSeat("新", 12, 0), s.start("a", "新", 12).ringing["a"])
    }

    @Test
    fun `全部を指す開始は無い`() {
        assertEquals(empty, empty.start(SeatAlarmState.ALL, "", 10))
    }

    @Test
    fun `検知した時刻を日本時間で出し、1 分以上遅れたら届いた時刻も出す`() {
        val at = 1_798_606_620_000 // 2026-12-30T04:57:00Z
        assertEquals("13:57 に停止を検知", RingingSeat("", at, at + 59_999).timeText(false))
        assertEquals("13:57 に停止を検知 (届いた 13:58)", RingingSeat("", at, at + 60_000).timeText(false))
        assertEquals("13:57 に送信", RingingSeat("", at, at - 5_000).timeText(true))
    }

    @Test
    fun `席は古い順に並べ、テストだけのときを見分ける`() {
        val test = empty.start("test", "試し", 60_000)
        assertTrue(test.testOnly)
        val both = test.start("a", "席A", 0)
        assertEquals(false, both.testOnly)
        assertEquals("席A\n9:00 に停止を検知\n試し\n9:01 に送信", both.describe())
    }
}
