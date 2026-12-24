package org.ippoan.employee

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class TrustedCallersTest {
    /** 一覧が壊れていると登録のたびに落ちる。同じ package が 2 回あると、androidx は最初の 1 件しか見ない */
    @Test
    fun listIsWellFormed() {
        val apps = JSONObject(File("src/main/res/raw/trusted_callers.json").readText()).getJSONArray("apps")
        val infos = (0 until apps.length()).map(apps::getJSONObject).map {
            assertEquals("android", it.getString("type"))
            it.getJSONObject("info")
        }
        assertEquals(
            listOf("com.android.chrome", "com.chrome.beta", "com.chrome.dev", "com.chrome.canary", "com.google.android.gms"),
            infos.map { it.getString("package_name") }
        )
        infos.forEach { info ->
            val signatures = info.getJSONArray("signatures")
            assertTrue(signatures.length() > 0)
            (0 until signatures.length()).map(signatures::getJSONObject).forEach {
                assertEquals("release", it.getString("build"))
                val fingerprint = it.getString("cert_fingerprint_sha256")
                assertTrue(fingerprint, Regex("([0-9A-F]{2}:){31}[0-9A-F]{2}").matches(fingerprint))
            }
        }
    }
}
