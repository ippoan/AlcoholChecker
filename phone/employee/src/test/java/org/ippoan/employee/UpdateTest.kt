package org.ippoan.employee

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UpdateTest {
    private val latest = """{"version_code": 11, "version_name": "0.1.8"}"""

    @Test
    fun opensTheApkOfThatVersion() = assertEquals(
        "https://github.com/ippoan/AlcoholChecker/releases/download/employee-v0.1.8/employee-release.apk",
        Update.apkUrl("0.1.8")
    )

    @Test
    fun offersOnlyNewerVersions() {
        assertEquals("0.1.8", Update.newer(latest, 10))
        assertNull(Update.newer(latest, 11))
        assertNull(Update.newer(latest, 12))
    }
}
