package org.ippoan.phonetenko

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneTenkoOfferTest {
    private val code = "Ab0_-".padEnd(43, 'x')

    private fun request(
        protocol: String = "openid4vci-v1", issuer: String = "https://alc.ippoan.org", code: String = this.code,
        id: String = "org.ippoan.employee-phone"
    ) = """{"protocol":"$protocol","data":{"credential_issuer":"$issuer",
        "credential_configuration_ids":["$id"],
        "grants":{"urn:ietf:params:oauth:grant-type:pre-authorized_code":{"pre-authorized_code":"$code"}}}}"""

    private fun parse(vararg requests: String) =
        PhoneTenkoOffer.parse("""{"requests":[${requests.joinToString(",")}]}""")?.let { it.issuer to it.code }

    @Test
    fun readsIssuerAndCode() {
        assertEquals("https://alc.ippoan.org" to code, parse(request()))
        assertEquals("https://alc.ippoan.org" to code, parse(request(protocol = "openid4vp-v1-unsigned"), request()))
        // どの会社のサーバーでもよい
        assertEquals("https://phone.example.co.jp:8443" to code, parse(request(issuer = "https://phone.example.co.jp:8443")))
    }

    @Test
    fun rejectsOthers() {
        assertNull(parse())
        assertNull(parse(request(protocol = "openid4vci1.0")))
        listOf(
            "", "http://alc.ippoan.org", "https://alc.ippoan.org/", "https://alc.ippoan.org/x", "https://a@alc.ippoan.org",
            "https://alc.ippoan.org?x", "https://alc.ippoan.org#x", "https://ALC.ippoan.org", "https://alc.ippoan.org\\n"
        ).forEach { assertNull(it, parse(request(issuer = it))) }
        assertNull(parse(request(id = "com.example.other")))
        assertNull(parse(request(code = "short")))
        assertNull(parse(request(code = "${code}x")))
        assertNull(parse("""{"protocol":"openid4vci-v1","data":{"credential_issuer":"https://alc.ippoan.org"}}"""))
        assertNull(parse("""{"protocol":"openid4vci-v1"}"""))
        assertNull(PhoneTenkoOffer.parse("ただの文字"))
        assertNull(PhoneTenkoOffer.parse("{}"))
    }

    @Test
    fun isFromOnlyTheSameOrigin() {
        val offer = PhoneTenkoOffer.parse("""{"requests":[${request()}]}""")!!
        assertTrue(offer.isFrom("https://alc.ippoan.org"))
        assertTrue(offer.isFrom("https://alc.ippoan.org/"))
        listOf(
            null, "", "https://alc.ippoan.org//", "https://ALC.ippoan.org", "https://other.example.co.jp",
            "https://alc.ippoan.org:8443", "http://alc.ippoan.org", "https://alc.ippoan.org.evil.example"
        ).forEach { assertFalse("$it", offer.isFrom(it)) }
    }
}
