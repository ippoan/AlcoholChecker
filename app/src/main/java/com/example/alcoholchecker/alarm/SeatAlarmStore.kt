package com.example.alcoholchecker.alarm

import android.content.Context
import android.util.Log
import org.json.JSONException
import org.json.JSONObject

/** 警報の状態。プロセスが落ちても続きから鳴らすため、書き終わるのを待って (commit) 保存する。 */
internal class SeatAlarmStore(ctx: Context) {
    private val prefs = ctx.getSharedPreferences("seat_alarm", Context.MODE_PRIVATE)

    var state: SeatAlarmState
        get() = try {
            val ringing = JSONObject(prefs.getString(KEY_RINGING, null) ?: "{}")
            val stops = JSONObject(prefs.getString(KEY_STOPS, null) ?: "{}")
            SeatAlarmState(
                ringing.keys().asSequence().associateWith {
                    val seat = ringing.getJSONObject(it)
                    RingingSeat(
                        seat.getString("label"),
                        seat.getLong("at"),
                        seat.getLong("received_at"),
                        if (seat.has("delivery_id")) seat.getString("delivery_id") else null,
                    )
                },
                stops.keys().asSequence().associateWith { stops.getLong(it) },
            )
        } catch (e: JSONException) {
            Log.e(TAG, "state unreadable", e)
            SeatAlarmState()
        }
        set(value) {
            val ringing = JSONObject()
            value.ringing.forEach { (id, seat) ->
                ringing.put(
                    id,
                    JSONObject().put("label", seat.label).put("at", seat.at)
                        .put("received_at", seat.receivedAt).put("delivery_id", seat.deliveryId),
                )
            }
            val stops = JSONObject()
            value.stops.forEach { (id, at) -> stops.put(id, at) }
            prefs.edit()
                .putString(KEY_RINGING, ringing.toString())
                .putString(KEY_STOPS, stops.toString())
                .commit()
        }

    /** 警報で上げる前のアラーム音量。戻し終えたら null */
    var savedVolume: Int?
        get() = prefs.getInt(KEY_VOLUME, -1).takeIf { it >= 0 }
        set(value) {
            prefs.edit().apply { if (value == null) remove(KEY_VOLUME) else putInt(KEY_VOLUME, value) }.commit()
        }

    /** 許可の案内を「閉じる」で消した。次に警報が届いて許可が足りなければ、また出す */
    var hintDismissed: Boolean
        get() = prefs.getBoolean(KEY_HINT_DISMISSED, false)
        set(value) = prefs.edit().putBoolean(KEY_HINT_DISMISSED, value).apply()

    private companion object {
        const val KEY_RINGING = "ringing"
        const val KEY_STOPS = "stops"
        const val KEY_VOLUME = "saved_volume"
        const val KEY_HINT_DISMISSED = "hint_dismissed"
    }
}
