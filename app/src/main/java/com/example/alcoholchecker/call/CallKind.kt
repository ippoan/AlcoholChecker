package com.example.alcoholchecker.call

/**
 * 着信の種類。部屋の ID の接頭辞で決める。
 *
 * 接頭辞の出どころは alc-app の `web/app/utils/it-tenko.ts` (`it-`・`screen-`・`phone-`) と
 * `web/app/utils/test-call-stream.ts` (`device-test_`)、signaling の `room-registry.ts` (`test-call-`)。変えるときは両方。
 *
 * @param label 着信の画面に出す名前
 * @param title 着信の通知の題
 * @param detail 名前の下に出す文
 */
enum class CallKind(
    val label: String,
    val title: String = "${label}の着信",
    val detail: String = "呼び出しています",
) {
    IT_TENKO("IT点呼", detail = "ドライバー点呼要求"),
    REMOTE_TENKO("遠隔点呼", detail = "ドライバー点呼要求"),
    SCREEN_SHARE("画面共有"),
    PHONE("電話"),
    TEST("呼び出しの試し", title = "呼び出しの試し"),
    ;

    /** 不在の通知の題 */
    val missedTitle: String get() = "不在: $title"

    companion object {
        fun of(roomId: String): CallKind = when {
            roomId.startsWith("it-") -> IT_TENKO
            roomId.startsWith("screen-") -> SCREEN_SHARE
            roomId.startsWith("phone-") -> PHONE
            roomId == IncomingCalls.TEST_ROOM_ID ||
                roomId.startsWith("device-test_") || roomId.startsWith("test-call-") -> TEST
            else -> REMOTE_TENKO
        }
    }
}
