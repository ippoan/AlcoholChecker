package com.example.alcoholchecker.call

import org.junit.Assert.assertEquals
import org.junit.Test

class CallKindTest {
    @Test
    fun `部屋の ID の接頭辞で種類を決める`() {
        val expected = mapOf(
            "it-1" to "IT点呼",
            "screen-1" to "画面共有",
            "screen-sys-1" to "画面共有",
            "phone-1" to "電話",
            "device-test_1" to "呼び出しの試し",
            "device-test_it1" to "呼び出しの試し",
            "test-call-1" to "呼び出しの試し",
            "fcm-test" to "呼び出しの試し",
            "0b5c" to "遠隔点呼",
        )
        assertEquals(expected, expected.mapValues { CallKind.of(it.key).label })
    }

    @Test
    fun `似た文字で始まる部屋は、ほかの種類にしない`() {
        for (roomId in listOf("item-1", "it", "it_1", "IT-1", "xit-1", "x-it-1", "screen1", "phone1", "")) {
            assertEquals(roomId, CallKind.REMOTE_TENKO, CallKind.of(roomId))
        }
    }

    @Test
    fun `通知の題は、試しにだけ「の着信」を付けない`() {
        assertEquals(
            listOf("IT点呼の着信", "遠隔点呼の着信", "画面共有の着信", "電話の着信", "呼び出しの試し"),
            CallKind.entries.map { it.title },
        )
        assertEquals("不在: IT点呼の着信", CallKind.IT_TENKO.missedTitle)
        assertEquals("不在: 呼び出しの試し", CallKind.TEST.missedTitle)
    }

    @Test
    fun `点呼要求と出すのは、点呼の 2 種類だけ`() {
        assertEquals(
            setOf(CallKind.IT_TENKO, CallKind.REMOTE_TENKO),
            CallKind.entries.filter { it.detail == "ドライバー点呼要求" }.toSet(),
        )
    }
}
