package com.example.alcoholchecker.call

/**
 * 着信が終わった理由と、終わった後に同じ部屋がまた届いても鳴らさない時間。
 *
 * サーバーは、どこかの部屋が変わるたびに今ある部屋をすべて送り直す。部屋の ID は使い回されるので、
 * 送り直しとかけ直しを FCM だけでは見分けられない。
 */
enum class CallEnd(val quietMs: Long) {
    /** この携帯で出た */
    ANSWERED(5 * 60_000L),

    /** ほかの端末が出た */
    ANSWERED_ELSEWHERE(5 * 60_000L),
    REJECTED(5 * 60_000L),

    /** 出ないまま鳴り終わった */
    MISSED(60_000L),

    /** 部屋の一覧から消えた (相手が切った) */
    GONE(60_000L);

    /** サーバーの「呼び出しの記録」へ知らせる名前 */
    val event: String get() = name.lowercase()
}

/**
 * 本物の呼び出しの、最初の知らせ (FCM) にだけ付くもの。
 * @param id 「呼び出しの記録」の id
 * @param roomId どの部屋の分か。知らせにはほかの部屋も並ぶので、別の部屋に付けないために見る
 * @param caller 呼んでいる乗務員の「営業所 氏名」。分からなければ null。ログに出さない
 */
class CallDelivery(val id: String, val roomId: String, val caller: String? = null) {
    companion object {
        fun of(data: Map<String, String>): CallDelivery? {
            if (data["type"] != "incoming_call") return null
            val id = data["delivery_id"]?.takeIf { it.isNotEmpty() } ?: return null
            val roomId = data["delivery_room_id"] ?: return null
            return CallDelivery(id, roomId, data["caller"]?.takeIf { it.isNotBlank() })
        }
    }
}

/**
 * 届いた着信 (時刻は端末の時計、ms)。
 * @param callerName 呼んでいる乗務員の「営業所 氏名」。分からなければ [CallKind.detail]
 * @param until ここまで鳴らす。過ぎたら不在
 * @param seen サーバーの部屋の一覧 (WebSocket) で見たことがある
 * @param screenRings 着信の画面が鳴らす。false なら通知が鳴らすか、席の警報中で鳴らさない
 * @param end 今の終わり方。出た後に部屋が消えれば [CallEnd.GONE] に替わる (鳴らさない時間を決める)
 * @param result 最初の終わり方。サーバーへ知らせるのはこちら
 * @param deliveryId この着信を知らせた FCM の記録の id。WebSocket で先に鳴ったら、FCM が届くまで null
 */
data class IncomingCall(
    val roomId: String,
    val callerName: String,
    val isTest: Boolean,
    val until: Long,
    val seen: Boolean = false,
    val screenRings: Boolean = false,
    val end: CallEnd? = null,
    val endedAt: Long = 0,
    val result: CallEnd? = null,
    val resultAt: Long = 0,
    val deliveryId: String? = null,
) {
    fun isRinging(now: Long): Boolean = end == null && now < until

    fun ended(reason: CallEnd, now: Long) = copy(
        end = reason,
        endedAt = now,
        result = result ?: reason,
        resultAt = if (result == null) now else resultAt,
    )

    /**
     * 後から届いた FCM の id と氏名を付ける。id がもう在れば、同じ部屋の別の送信なので id は替えない。
     * 別の部屋の分なら何も変えない
     */
    fun withDelivery(delivery: CallDelivery) = if (delivery.roomId != roomId) this else copy(
        deliveryId = deliveryId ?: delivery.id,
        callerName = delivery.caller ?: callerName,
    )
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

    private const val FIRST_DELAY_MS = 5_000L
    private const val MAX_DELAY_MS = 5 * 60_000L

    /**
     * 新しい着信として鳴らすか。
     * @param fromList 部屋の一覧に現れた。一度消えたのを見た部屋なら、確かにかけ直しなので待たずに鳴らす
     */
    fun isNew(known: IncomingCall?, now: Long, fromList: Boolean): Boolean = when {
        known == null -> true
        // 「試す」は人が押したもの。いま鳴っていなければ必ず鳴らす
        known.isTest -> !known.isRinging(now)
        known.end == null -> now >= known.until + CallEnd.MISSED.quietMs
        known.end == CallEnd.GONE && fromList -> true
        else -> now >= known.endedAt + known.end.quietMs
    }

    /** 今ある部屋の一覧が届いた後の、その着信。変わらなければ同じものを返す */
    fun afterList(call: IncomingCall, rooms: Set<String>, now: Long): IncomingCall = when {
        call.roomId in rooms -> if (call.seen) call else call.copy(seen = true)
        // 一覧で見ていない部屋は、この端末に見せない部屋かもしれないので、切れたとは言えない
        !call.seen || call.end == CallEnd.GONE -> call
        else -> call.ended(CallEnd.GONE, now)
    }

    fun presentation(alarmRinging: Boolean, canOpenDirectly: Boolean): CallPresentation = when {
        alarmRinging -> CallPresentation.SILENT
        canOpenDirectly -> CallPresentation.DIRECT
        else -> CallPresentation.FULL_SCREEN
    }

    /** 続けて [failures] 回つながらなかった後の待ち時間。5 秒から倍に伸ばし、5 分で止める */
    fun reconnectDelay(failures: Int): Long =
        (FIRST_DELAY_MS shl (failures - 1).coerceIn(0, 10)).coerceAtMost(MAX_DELAY_MS)
}
