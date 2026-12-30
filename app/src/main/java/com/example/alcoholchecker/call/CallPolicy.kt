package com.example.alcoholchecker.call

/**
 * 届いた着信 (時刻は端末の時計、ms)。
 * @param until ここまで鳴らす。過ぎたら不在
 * @param endedAt 出た・拒否した・取り消された・不在になった時刻。まだなら null
 */
data class IncomingCall(
    val roomId: String,
    val callerName: String,
    val isTest: Boolean,
    val until: Long,
    val endedAt: Long? = null,
) {
    fun isRinging(now: Long): Boolean = endedAt == null && now < until
}

/** 着信の出し方 */
enum class CallPresentation {
    /** 着信の画面を直接開き、画面が鳴らす */
    DIRECT,

    /** 全画面の通知で出し、通知が鳴らす。裏からは画面を直接開けないため */
    FULL_SCREEN,

    /** 音を出さない通知だけ。席の警報が鳴っている間 */
    SILENT,
}

/** Android に依らない判定 */
object CallPolicy {
    const val RING_MS = 60_000L

    /** 終わった着信を覚えておく時間 */
    const val REMEMBER_MS = 5 * 60_000L

    private const val FIRST_DELAY_MS = 5_000L
    private const val MAX_DELAY_MS = 5 * 60_000L

    /**
     * 新しい着信として鳴らすか。サーバーは、どこかの部屋が変わるたびに今ある部屋をすべて送り直すので、
     * 終わったばかりの部屋がまた届く。
     */
    fun isNew(known: IncomingCall?, now: Long): Boolean =
        known == null || now >= (known.endedAt ?: known.until) + REMEMBER_MS

    fun presentation(alarmRinging: Boolean, canOpenDirectly: Boolean): CallPresentation = when {
        alarmRinging -> CallPresentation.SILENT
        canOpenDirectly -> CallPresentation.DIRECT
        else -> CallPresentation.FULL_SCREEN
    }

    /** 続けて [failures] 回つながらなかった後の待ち時間。5 秒から倍に伸ばし、5 分で止める */
    fun reconnectDelay(failures: Int): Long =
        (FIRST_DELAY_MS shl (failures - 1).coerceIn(0, 10)).coerceAtMost(MAX_DELAY_MS)
}
