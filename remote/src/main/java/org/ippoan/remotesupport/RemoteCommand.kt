package org.ippoan.remotesupport

import org.json.JSONException
import org.json.JSONObject

/**
 * 管理者の画面から届く操作。形は alc-app の `web/app/utils/remote-pointer.ts` の `RemotePointer` と同じ
 * (`{type:'pointer', pointer:{t:…}}`)。位置は共有画面に対する割合 0..1。
 */
sealed class RemoteCommand {
    enum class Finger { DOWN, UP, MOVE }

    data class Touch(val finger: Finger, val x: Float, val y: Float) : RemoteCommand()

    /** ホイール (下 = true) */
    data class Wheel(val x: Float, val y: Float, val down: Boolean) : RemoteCommand()

    /** [phoneInfo] で知らせたボタン */
    data class Button(val id: String) : RemoteCommand()

    /** 選んでいる入力欄に入れる文字。ログに出さない (data class にすると toString で出る) */
    class Type(val text: String) : RemoteCommand()

    companion object {
        /** 1 回に入れられる文字数 (管理者の画面の PHONE_INPUT_MAX と同じ) */
        const val TEXT_MAX = 500

        /** 操作でない・形が違う・この携帯では使わないものは null。 */
        fun parse(message: String): RemoteCommand? = try {
            val json = JSONObject(message)
            if (json.optString("type") == "pointer") parsePointer(json.getJSONObject("pointer")) else null
        } catch (e: JSONException) {
            null
        }

        private fun parsePointer(p: JSONObject): RemoteCommand? = when (p.getString("t")) {
            "touch" -> when (p.getInt("a")) {
                0 -> Finger.DOWN
                1 -> Finger.UP
                2 -> Finger.MOVE
                else -> null
            }?.let { finger -> ratio(p, "x")?.let { x -> ratio(p, "y")?.let { y -> Touch(finger, x, y) } } }
            "wheel" -> ratio(p, "x")?.let { x -> ratio(p, "y")?.let { y -> Wheel(x, y, p.getDouble("d") > 0) } }
            "button" -> Button(p.getString("id"))
            "input" -> p.getString("secret")
                .takeIf { p.getString("id") == "type" && it.isNotEmpty() && it.length <= TEXT_MAX }
                ?.let { Type(it) }
            else -> null
        }

        private fun ratio(p: JSONObject, name: String): Float? =
            p.getDouble(name).takeIf { it in 0.0..1.0 }?.toFloat()
    }
}
