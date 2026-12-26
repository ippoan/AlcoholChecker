package org.ippoan.employee

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.role.RoleManager
import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.telecom.Call
import android.telecom.CallScreeningService
import android.telecom.TelecomManager
import androidx.annotation.RequiresApi

/**
 * 着信の番号が会社の連絡先にあれば、名前を通知と、着信の画面に重ねる帯 ([CallerBand]) で出す。本人が「発信者情報のアプリ」に選んだときだけ OS が呼ぶ
 * (Android 10 から)。携帯の電話帳にある番号では呼ばれず、電話のアプリが名前を出す。
 *
 * ★ どの着信もそのまま鳴らす (止める・記録から消すことはしない)。番号と名前はログに出さない
 */
class CallerNameService : CallScreeningService() {
    override fun onScreenCall(details: Call.Details) {
        // 名前を調べるより先に答える (5 秒答えないと OS が待つのをやめる)
        respondToCall(details, CallResponse.Builder().build())
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || details.callDirection != Call.Details.DIRECTION_INCOMING) return
        val number = details.handle?.schemeSpecificPart ?: return
        val contact = Contacts.saved(this)?.let { findCaller(it, number) } ?: return
        show(contact, localNumber(number))
        CallerBand.show(this, contact)
    }

    private fun show(contact: Contact, number: String) = synchronized(CallerNameService) {
        ringing = number to SystemClock.elapsedRealtime()
        // 電話のアプリが名前を出す携帯だと分かっているか、もう聞きに来ていた
        if (prefs(this).getString(NAMING_DIALER, null).let { it != null && it == dialer(this) } ||
            isRecent(shownByDialer, number)
        ) return
        val manager = getSystemService(NotificationManager::class.java)
        // 着信音に重ねて鳴らさず、画面の上に出すだけ
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.caller_channel), NotificationManager.IMPORTANCE_HIGH).apply {
                setSound(null, null)
                enableVibration(false)
            }
        )
        manager.notify(
            number.hashCode(),
            Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentTitle(getString(R.string.caller_title, getString(R.string.caller_by_app, contact.name)))
                .setContentText(contact.kana ?: getString(R.string.app_name))
                .setCategory(Notification.CATEGORY_CALL)
                // ロック中の画面にも名前を出す (誰からかを見るための通知なので)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setTimeoutAfter(SHOW_MS)
                .setAutoCancel(true)
                // 番号の入った電話の画面を開くだけで、発信は本人が押す
                .addAction(
                    Notification.Action.Builder(
                        null, getString(R.string.caller_call_back),
                        PendingIntent.getActivity(
                            this, 0, Contacts.dialIntent(number),
                            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                        )
                    ).build()
                )
                .build()
        )
    }

    companion object {
        private const val CHANNEL = "caller"
        private const val SHOW_MS = 60_000L

        /** 電話のアプリに最後に名前を答えた番号と、その時刻 */
        private var shownByDialer: Pair<String, Long>? = null

        /** 最後に名前を見つけた着信の番号と、その時刻 */
        private var ringing: Pair<String, Long>? = null

        /** 着信のときに名前を聞きに来た電話のアプリ。本人が電話のアプリを替えたら、覚え直す */
        private const val NAMING_DIALER = "naming_dialer"

        private fun prefs(context: Context) = context.getSharedPreferences("caller", Context.MODE_PRIVATE)

        /** いつも使う電話のアプリ */
        internal fun dialer(context: Context): String? =
            context.getSystemService(TelecomManager::class.java).defaultDialerPackage

        private fun isRecent(call: Pair<String, Long>?, number: String) =
            call != null && call.first == number && SystemClock.elapsedRealtime() - call.second < SHOW_MS

        /**
         * 電話のアプリに名前を答えた ([CallerDirectoryProvider])。電話のアプリが着信の画面にも不在着信の通知にも
         * 名前を出すので、同じ人の通知が 2 つ並ばないよう、こちらの通知は引っ込める (ユーザーの決定 2026-12-26)。
         * 着信のときに聞きに来た電話のアプリは覚え、次からは初めから出さない (履歴を開いただけのときは覚えない)
         */
        internal fun answeredDialer(context: Context, number: String) = synchronized(this) {
            val local = localNumber(number)
            shownByDialer = local to SystemClock.elapsedRealtime()
            if (isRecent(ringing, local)) prefs(context).edit().putString(NAMING_DIALER, dialer(context)).apply()
            context.getSystemService(NotificationManager::class.java).cancel(local.hashCode())
        }

        /** 会社の連絡先のうち、その番号の人。2 人以上が同じ番号なら、決めずに null */
        internal fun findCaller(contacts: List<Contact>, number: String): Contact? {
            val local = localNumber(number)
            return contacts.filter { local in it.phones }.singleOrNull()
        }

        /** `+81 90-…` を `090…` に揃える (サーバーの番号と同じ形) */
        internal fun localNumber(number: String): String {
            val digits = number.filter { it in '0'..'9' }
            return if (number.trimStart().startsWith("+81")) "0" + digits.drop(2).removePrefix("0") else digits
        }

        /** この携帯で使えるか (Android 10 から。電話の無い機種では使えない) */
        fun isAvailable(context: Context): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            roles(context).isRoleAvailable(RoleManager.ROLE_CALL_SCREENING)

        /** 本人が「発信者情報のアプリ」に選んでいるか */
        fun isChosen(context: Context): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            roles(context).isRoleHeld(RoleManager.ROLE_CALL_SCREENING)

        /** 使えて、まだ選ばれていないか */
        fun canAsk(context: Context): Boolean = isAvailable(context) && !isChosen(context)

        /** 名前を通知で出せるか (アプリの通知か、この種類の通知を切っていると出ない) */
        fun canNotify(context: Context): Boolean = context.getSystemService(NotificationManager::class.java).run {
            areNotificationsEnabled() &&
                getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
        }

        @RequiresApi(Build.VERSION_CODES.Q)
        fun askIntent(context: Context) = roles(context).createRequestRoleIntent(RoleManager.ROLE_CALL_SCREENING)

        @RequiresApi(Build.VERSION_CODES.Q)
        private fun roles(context: Context) = context.getSystemService(RoleManager::class.java)
    }
}
