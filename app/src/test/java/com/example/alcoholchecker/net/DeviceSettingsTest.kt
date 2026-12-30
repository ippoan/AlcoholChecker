package com.example.alcoholchecker.net

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceSettingsTest {
    private fun settings(callEnabled: Boolean, schedule: String) = DeviceSettings(
        JSONObject("""{"status":"active","call_enabled":$callEnabled,"always_on":false,"call_schedule":$schedule}"""),
    )

    /** 時間帯の中の enabled は、わざと call_enabled と逆にする */
    private fun hours(enabled: Boolean) =
        """{"enabled":$enabled,"startHour":22,"startMin":30,"endHour":6,"endMin":0,"days":[1,2]}"""

    @Test
    fun `時間帯なしは enabled だけを call_enabled に合わせて作る`() {
        for (on in listOf(true, false)) {
            val schedule = settings(on, "null").schedule
            assertEquals(setOf("enabled"), schedule.keySet())
            assertEquals(on, schedule.getBoolean("enabled"))
        }
    }

    @Test
    fun `時間帯ありは時間と曜日を残し、enabled を call_enabled に合わせる`() {
        for (on in listOf(true, false)) {
            val schedule = settings(on, hours(!on)).schedule
            assertTrue(schedule.similar(JSONObject(hours(on))))
        }
    }

    @Test
    fun `欄が無ければ、着信はオフ・常時起動はオン`() {
        val settings = DeviceSettings(JSONObject("{}"))
        assertFalse(settings.callEnabled)
        assertTrue(settings.alwaysOn)
        assertEquals("", settings.status)
        assertFalse(settings.schedule.getBoolean("enabled"))
    }
}
