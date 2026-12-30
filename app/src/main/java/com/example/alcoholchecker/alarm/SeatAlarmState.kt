package com.example.alcoholchecker.alarm

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * 鳴っている席 (時刻は ms)。
 * @param at 停止を検知したサーバーの時刻。順序の判定にも使う。送り直しでも変わらない
 * @param receivedAt 携帯に届いた時刻
 * @param deliveryId その 1 通の記録の id ([SeatAlarmReceipts])
 */
data class RingingSeat(
    val label: String,
    val at: Long,
    val receivedAt: Long,
    val deliveryId: String? = null,
) {
    /** 「13:57 に停止を検知」。1 分以上遅れて届いたら、届いた時刻も付ける */
    fun timeText(test: Boolean): String {
        val sent = clock(at) + if (test) " に送信" else " に停止を検知"
        return if (receivedAt - at >= LATE_MS) "$sent (届いた ${clock(receivedAt)})" else sent
    }

    private companion object {
        const val LATE_MS = 60_000L
        val FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("H:mm").withZone(ZoneId.of("Asia/Tokyo"))
        fun clock(ms: Long): String = FORMAT.format(Instant.ofEpochMilli(ms))
    }
}

/**
 * 席の警報の順序の判定。Android に依らない。
 *
 * FCM は届く順を約束しないので、席ごと (と [ALL]) の最後の停止の `at` を覚え、それ以前の開始を捨てる。
 */
data class SeatAlarmState(
    val ringing: Map<String, RingingSeat> = emptyMap(),
    val stops: Map<String, Long> = emptyMap(),
) {
    fun start(seatId: String, seat: RingingSeat): SeatAlarmState {
        if (seatId == ALL) return this
        val stoppedAt = maxOf(stops[seatId] ?: Long.MIN_VALUE, stops[ALL] ?: Long.MIN_VALUE)
        if (seat.at <= stoppedAt) return this
        val current = ringing[seatId]
        if (current != null && current.at >= seat.at) return this
        return copy(ringing = ringing + (seatId to seat))
    }

    /** サーバーからの停止。それより後に始まった警報は止めない */
    fun stop(seatId: String, at: Long): SeatAlarmState = SeatAlarmState(
        ringing = ringing.filterNot { (id, seat) -> (seatId == ALL || id == seatId) && seat.at <= at },
        stops = stops + (seatId to maxOf(at, stops[seatId] ?: Long.MIN_VALUE)),
    )

    /** 携帯で「止める」を押した。止めた席の、同じ `at` 以前の開始は後から届いても鳴らさない */
    fun dismiss(): SeatAlarmState =
        ringing.entries.fold(this) { state, (id, seat) -> state.stop(id, seat.at) }

    /** 本物の席が鳴っておらず、「警報を試す」だけか */
    val testOnly: Boolean get() = ringing.keys == setOf(TEST)

    /** 画面と通知に出す文。古い順に、席ごとに名前と時刻 */
    fun describe(): String = ringing.entries.sortedBy { it.value.at }
        .joinToString("\n") { (id, seat) -> "${seat.label}\n${seat.timeText(id == TEST)}" }

    companion object {
        /** 管理者の画面の「警報を試す」の席 */
        const val TEST = "test"

        /** すべての席 (停止だけ) */
        const val ALL = "*"
    }
}
