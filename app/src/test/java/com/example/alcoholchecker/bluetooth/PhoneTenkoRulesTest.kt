package com.example.alcoholchecker.bluetooth

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneTenkoRulesTest {
    private val call = ByteArray(8) { 1 }
    private val nextCall = ByteArray(8) { 2 }

    private fun answer(startedAt: Long) = PhoneTenkoRules.Answer(call, startedAt, startedAt + 8_000)

    @Test
    fun `チップは intent の type でもレコードの type でも見分ける`() {
        assertTrue(PhoneTenkoRules.isChip("application/vnd.ippoan.phone-tenko", null))
        assertTrue(PhoneTenkoRules.isChip(null, "application/vnd.ippoan.phone-tenko"))
        assertTrue(PhoneTenkoRules.isChip(null, "Application/Vnd.Ippoan.Phone-Tenko"))
    }

    @Test
    fun `免許証・社員証・ほかの NDEF はチップとみない`() {
        assertFalse(PhoneTenkoRules.isChip(null, null)) // NDEF の無いカード
        assertFalse(PhoneTenkoRules.isChip(null, "text/plain"))
        assertFalse(PhoneTenkoRules.isChip("text/plain", "text/vcard"))
        assertFalse(PhoneTenkoRules.isChip(null, "application/vnd.ippoan.phone-tenko2"))
    }

    @Test
    fun `待ち受けは、答えが十分残っている間は出し直さない`() {
        assertTrue(PhoneTenkoRules.answersCall(10_000, null))
        assertFalse(PhoneTenkoRules.answersCall(10_000, answer(10_000)))
        assertFalse(PhoneTenkoRules.answersCall(15_999, answer(10_000)))
        assertTrue(PhoneTenkoRules.answersCall(16_000, answer(10_000)))
    }

    @Test
    fun `触れたときは、前の答えが残っていても出し直す`() {
        assertTrue(PhoneTenkoRules.answersTouch(12_500, 12_000, call, null))
        assertTrue(PhoneTenkoRules.answersTouch(12_500, 12_000, call, answer(11_000)))
    }

    @Test
    fun `触れた後に待ち受けが同じ呼びに答えていたら、二重に答えない`() {
        assertFalse(PhoneTenkoRules.answersTouch(12_500, 12_000, call, answer(12_300)))
        assertTrue(PhoneTenkoRules.answersTouch(12_500, 12_000, nextCall, answer(12_300)))
        assertTrue(PhoneTenkoRules.answersTouch(20_300, 12_000, call, answer(12_300)))
    }

    @Test
    fun `触れて答えた後に、待ち受けが同じ呼びを受けても答えない`() {
        assertFalse(PhoneTenkoRules.answersCall(12_600, answer(12_500)))
    }

    @Test
    fun `チップの scan は 30 秒に 4 回まで`() {
        val budget = BleScanBudget()
        for (at in listOf(1_000L, 2_000L, 3_000L, 4_000L)) assertTrue(budget.tryTouch(at))
        assertFalse(budget.tryTouch(5_000))
        assertFalse(budget.tryTouch(30_999))
        assertTrue(budget.tryTouch(31_000)) // 最初の 1 回が 30 秒より前になった
        assertFalse(budget.tryTouch(31_500))
    }

    @Test
    fun `ほかの scan の開始も数える`() {
        val budget = BleScanBudget()
        repeat(3) { budget.record(1_000) }
        assertTrue(budget.tryTouch(2_000))
        assertFalse(budget.tryTouch(3_000))
        repeat(10) { budget.record(4_000) }
        assertFalse(budget.tryTouch(33_999))
        assertTrue(budget.tryTouch(34_000))
    }
}
