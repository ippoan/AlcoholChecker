package org.ippoan.phonetenko

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class PhoneTenkoSiteTest {
    private val issuer = "https://phone.example.co.jp"

    private fun guide(change: JSONObject.() -> Unit = {}) = JSONObject()
        .put("versions", JSONArray().put(1).put(2))
        .put("issuer", issuer)
        .put("endpoints", JSONObject()
            .put("claim", "$issuer/claim")
            .put("unregister", "$issuer/unregister")
            .put("contacts", "https://auth.example.co.jp/contacts")
            .put("status", "https://auth.example.co.jp/status")
            .put("support_token", "https://auth.example.co.jp/token")
            .put("signaling", "wss://rtc.example.co.jp"))
        .apply(change)

    private fun JSONObject.endpoint(name: String, value: Any?) = getJSONObject("endpoints").put(name, value)

    private fun rejects(change: JSONObject.() -> Unit) {
        assertThrows(Exception::class.java) { PhoneTenkoSite.parse(issuer, guide(change)) }
    }

    @Test
    fun readsAndWritesBack() {
        val site = PhoneTenkoSite.parse(issuer, guide())
        assertEquals("https://auth.example.co.jp/contacts", site.contacts)
        assertEquals("https://auth.example.co.jp/status", site.status)
        assertEquals("wss://rtc.example.co.jp", site.support?.signaling)
        assertEquals(site, PhoneTenkoSite.parse(issuer, JSONObject(site.toJson().toString())))
        val default = PhoneTenkoSite.DEFAULT
        assertEquals(default, PhoneTenkoSite.parse(default.issuer, JSONObject(default.toJson().toString())))
    }

    @Test
    fun missingEndpointsTurnFeaturesOff() {
        val none = PhoneTenkoSite.parse(issuer, guide { endpoint("contacts", null); endpoint("status", null); endpoint("signaling", JSONObject.NULL) })
        assertNull(none.contacts)
        assertNull(none.status)
        assertNull(none.support)
        assertEquals(none, PhoneTenkoSite.parse(issuer, JSONObject(none.toJson().toString())))
    }

    @Test
    fun rejectsOthers() {
        rejects { put("versions", JSONArray().put(2)) }
        rejects { remove("versions") }
        rejects { put("issuer", "https://other.example.co.jp") }
        rejects { put("issuer", "$issuer/") }
        rejects { endpoint("claim", null) }
        rejects { endpoint("unregister", null) }
        rejects { endpoint("claim", "http://phone.example.co.jp/claim") }
        rejects { endpoint("contacts", "https://a@phone.example.co.jp/contacts") }
        rejects { endpoint("signaling", "ws://rtc.example.co.jp") }
    }
}
