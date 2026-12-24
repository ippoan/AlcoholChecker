package org.ippoan.phonetenko

import org.junit.Assert.assertEquals
import org.junit.Test
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class PhoneTenkoProtocolTest {
    private fun hmac(message: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(ByteArray(32) { it.toByte() }, "HmacSHA256"))
        doFinal(message)
    }

    /** サーバー (alc-people-worker の phone_tenko.rs) の試験と同じ計算例 */
    @Test
    fun supportMacMatchesTheServer() = assertEquals(
        "31f90f622feddbba2ded87e9a0037831c4e1cb83ea3b9881bd4d9838842e54da",
        PhoneTenkoProtocol.supportMac(
            "11111111-1111-1111-1111-111111111111", "22222222-2222-2222-2222-222222222222", 1_800_000_000, ::hmac
        ).joinToString("") { "%02x".format(it) }
    )

    @Test
    fun statusMacMatchesTheServer() = assertEquals(
        "719ba5aab960d46803d7f49a5fde5d1cb8a073bde78fb1ac950aa997933bc3a9",
        PhoneTenkoProtocol.statusMac(
            "11111111-1111-1111-1111-111111111111", "22222222-2222-2222-2222-222222222222", 1_800_000_000, ::hmac
        ).joinToString("") { "%02x".format(it) }
    )
}
