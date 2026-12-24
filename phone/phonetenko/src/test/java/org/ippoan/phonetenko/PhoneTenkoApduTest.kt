package org.ippoan.phonetenko

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** 数字は取り決めの計算例 (鍵 00..1f、状態 5a)。点呼端末・サーバーと同じ値になること。 */
class PhoneTenkoApduTest {
    private val select = "00a4040008f0414c4348434502"
    private val sign = "801000000c" + "0011223344556677" + "01020304"
    private val encryptedStatus = "aa"
    private val mac = "735ad0bc00e602a5237cc45c"

    private fun hmac(message: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(ByteArray(32) { it.toByte() }, "HmacSHA256"))
        doFinal(message)
    }

    private fun bytes(hex: String) = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }

    private fun reply(apdu: String, selected: Boolean = true): String =
        when (val command = PhoneTenkoApdu.parse(bytes(apdu), selected)) {
            is PhoneTenkoApdu.Command.Select -> "select"
            is PhoneTenkoApdu.Command.Sign -> hex(PhoneTenkoApdu.answer(command, 0x5a, ::hmac))
            is PhoneTenkoApdu.Command.Reject -> hex(command.response)
        }

    @Test
    fun acceptsSelectWithOrWithoutLe() {
        assertEquals("select", reply(select, selected = false))
        assertEquals("select", reply(select + "00", selected = false))
    }

    @Test
    fun signsAfterSelect() {
        assertEquals(encryptedStatus + mac + "9000", reply(sign))
        assertEquals(encryptedStatus + mac + "9000", reply(sign + "00"))
    }

    @Test
    fun rejectsSignWithoutSelect() = assertEquals("6d00", reply(sign + "00", selected = false))

    @Test
    fun rejectsWrongLength() {
        assertEquals("6a80", reply(sign.dropLast(2)))
        assertEquals("6a80", reply(sign + "0000"))
        assertEquals("6a80", reply(sign.replaceRange(8, 10, "0b")))
        assertEquals("6a80", reply("80100000"))
    }

    @Test
    fun rejectsUnknownCommands() {
        assertEquals("6a80", reply(select.dropLast(2) + "01"))
        assertEquals("6d00", reply("801001" + sign.drop(6)))
        assertEquals("6d00", reply("00b0000000"))
        assertEquals("6d00", reply(""))
        assertEquals("6d00", hex((PhoneTenkoApdu.parse(null, true) as PhoneTenkoApdu.Command.Reject).response))
    }

    @Test
    fun bluetoothAnswerUsesTheSameMac() = assertEquals(
        "414c4352" + encryptedStatus + "01020304" + mac,
        hex(PhoneTenkoProtocol.answer(bytes("0011223344556677"), 0x5a, bytes("01020304"), ::hmac))
    )

    /** 携帯の鍵 (Keystore) は遅いので、答え 1 つに 1 回だけ。その結果は使い終わったら残さない。 */
    @Test
    fun usesThePhoneKeyOnceAndWipesTheResult() {
        val results = mutableListOf<ByteArray>()
        val counting = { message: ByteArray -> hmac(message).also { results += it } }
        PhoneTenkoProtocol.answer(bytes("0011223344556677"), 0x5a, bytes("01020304"), counting)
        assertEquals(1, results.size)
        PhoneTenkoApdu.answer(PhoneTenkoApdu.parse(bytes(sign), true) as PhoneTenkoApdu.Command.Sign, 0x5a, counting)
        assertEquals(2, results.size)
        results.forEach { assertArrayEquals(ByteArray(32), it) }
    }

    @Test
    fun encryptedStatusChangesWithTheNonce() {
        fun encrypted(nonce: String) =
            PhoneTenkoProtocol.sealStatus(bytes("0011223344556677"), 0x5a, bytes(nonce), ::hmac).status
        assertNotEquals(encrypted("01020304"), encrypted("01020305"))
    }

    @Test
    fun unregisterMac() = assertEquals(
        "48e4e7d6a0e66de279902dc829b345768f85bf0360546a4329448dda6aba60da",
        hex(
            PhoneTenkoProtocol.unregisterMac(
                "11111111-1111-1111-1111-111111111111", "22222222-2222-2222-2222-222222222222", ::hmac
            )
        )
    )

    @Test
    fun statusByte() {
        assertEquals(0x5a.toByte(), PhoneTenkoProtocol.status(false, 90))
        assertEquals(0xe4.toByte(), PhoneTenkoProtocol.status(true, 100))
    }
}
