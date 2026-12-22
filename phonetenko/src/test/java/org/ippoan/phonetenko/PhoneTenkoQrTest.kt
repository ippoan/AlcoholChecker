package org.ippoan.phonetenko

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PhoneTenkoQrTest {
    private val code = "Ab0_-".padEnd(43, 'x')

    @Test
    fun readsCode() =
        assertEquals(code, PhoneTenkoQr.parseCode("https://alc.ippoan.org/phone-tenko-register?c=$code"))

    @Test
    fun rejectsOthers() {
        listOf(
            null,
            "",
            "ただの文字",
            code,
            "http://alc.ippoan.org/phone-tenko-register?c=$code",
            "https://alc-staging.ippoan.org/phone-tenko-register?c=$code",
            "https://alc.ippoan.org.example.com/phone-tenko-register?c=$code",
            "https://user@alc.ippoan.org/phone-tenko-register?c=$code",
            "https://alc.ippoan.org:8443/phone-tenko-register?c=$code",
            "https://alc.ippoan.org/device-claim?c=$code",
            "https://alc.ippoan.org/phone-tenko-register",
            "https://alc.ippoan.org/phone-tenko-register?c=",
            "https://alc.ippoan.org/phone-tenko-register?c=${code}x"
        ).forEach { assertNull(it, PhoneTenkoQr.parseCode(it)) }
    }
}
