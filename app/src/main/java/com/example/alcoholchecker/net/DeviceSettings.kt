package com.example.alcoholchecker.net

import android.content.Context
import com.example.alcoholchecker.call.RoomWatcher
import org.json.JSONObject

/** サーバーの端末の設定 (`GET /api/devices/settings/{id}`) のうち、着信と常時起動の分 */
class DeviceSettings(json: JSONObject) {
    val status: String = json.optString("status", "")
    val callEnabled: Boolean = json.optBoolean("call_enabled", false)
    val alwaysOn: Boolean = json.optBoolean("always_on", true)

    /** 着信を受ける時間帯。`enabled` は call_enabled に合わせる。時間帯が無ければ `enabled` だけ */
    val schedule: JSONObject =
        JSONObject((json.optJSONObject("call_schedule") ?: JSONObject()).toString()).put("enabled", callEnabled)

    companion object {
        /**
         * 設定の応答を保存する。RoomWatcher は保存した時間帯をつなぐたびにサーバーへ送るので、
         * 古いままだと、画面で変えた設定を元に戻してしまう。つながっていれば今の分もすぐ送る。
         */
        fun save(ctx: Context, response: String): DeviceSettings {
            val settings = DeviceSettings(JSONObject(response))
            ctx.getSharedPreferences("device_settings", Context.MODE_PRIVATE).edit()
                .putBoolean("call_enabled", settings.callEnabled)
                .putBoolean("always_on", settings.alwaysOn)
                .apply()
            ctx.getSharedPreferences("call_settings", Context.MODE_PRIVATE).edit()
                .putString("schedule", settings.schedule.toString())
                .apply()
            RoomWatcher.activeInstance?.takeIf { it.isConnected }?.sendSchedule()
            return settings
        }
    }
}
