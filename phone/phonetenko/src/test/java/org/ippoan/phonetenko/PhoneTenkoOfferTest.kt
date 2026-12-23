package org.ippoan.phonetenko

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PhoneTenkoOfferTest {
    private val code = "Ab0_-".padEnd(43, 'x')

    private fun request(
        protocol: String = "openid4vci-v1", issuer: String = "https://alc.ippoan.org", code: String = this.code
    ) = """{"protocol":"$protocol","data":{"credential_issuer":"$issuer",
        "credential_configuration_ids":["org.ippoan.employee-phone"],
        "grants":{"urn:ietf:params:oauth:grant-type:pre-authorized_code":{"pre-authorized_code":"$code"}}}}"""

    private fun parse(vararg requests: String) =
        PhoneTenkoOffer.parseCode("""{"requests":[${requests.joinToString(",")}]}""")

    @Test
    fun readsCode() {
        assertEquals(code, parse(request()))
        assertEquals(code, parse(request(protocol = "openid4vp-v1-unsigned"), request()))
    }

    @Test
    fun rejectsOthers() {
        assertNull(parse())
        assertNull(parse(request(protocol = "openid4vci1.0")))
        assertNull(parse(request(issuer = "https://alc.ippoan.org.example.com")))
        assertNull(parse(request(code = "short")))
        assertNull(parse(request(code = "${code}x")))
        assertNull(parse("""{"protocol":"openid4vci-v1","data":{"credential_issuer":"https://alc.ippoan.org"}}"""))
        assertNull(parse("""{"protocol":"openid4vci-v1"}"""))
        assertNull(PhoneTenkoOffer.parseCode("ただの文字"))
        assertNull(PhoneTenkoOffer.parseCode("{}"))
    }
}
