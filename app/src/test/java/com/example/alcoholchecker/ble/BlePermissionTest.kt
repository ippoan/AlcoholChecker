package com.example.alcoholchecker.ble

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BlePermissionTest {
    @Test
    fun `空の結果は許可ではない`() {
        assertFalse(isBleGranted(emptyMap()))
    }

    @Test
    fun `すべて許可されたときだけ許可とする`() {
        assertTrue(isBleGranted(mapOf("scan" to true, "connect" to true)))
        assertFalse(isBleGranted(mapOf("scan" to true, "connect" to false)))
        assertFalse(isBleGranted(mapOf("scan" to false)))
    }
}
