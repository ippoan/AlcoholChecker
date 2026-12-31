package com.example.alcoholchecker.alarm

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import com.example.alcoholchecker.net.DeviceToken
import com.example.alcoholchecker.net.EnvironmentStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** まだ送れていない知らせ 1 件。[elapsedAt] は出来事のときの `elapsedRealtime`、[boot] は端末の起動の回数 */
internal data class SeatAlarmReceipt(
    val deliveryId: String,
    val event: String,
    val priority: String?,
    val elapsedAt: Long,
    val boot: Int,
) {
    /** 出来事からの経過 (ms)。再起動をまたいだら分からないので null。サーバーが受ける 24 時間を超えても null */
    fun elapsed(now: Long, currentBoot: Int): Long? =
        (now - elapsedAt).takeIf { boot == currentBoot && it in 0..MAX_AGE_MS }

    private companion object {
        const val MAX_AGE_MS = 24 * 60 * 60_000L
    }
}

/**
 * 警報と点呼の着信が「届いた」「止めた」と、着信の結果 (`CallEnd.event`) をサーバーへ知らせる。
 * 鳴らす処理とは別に走り、失敗しても影響しない。
 *
 * 5 秒・30 秒で 2 回だけ送り直し、だめなら残して、次の FCM かアプリを開いたときに送る。
 */
internal object SeatAlarmReceipts {
    const val RECEIVED = "received"
    const val STOPPED = "stopped"

    private const val PREFS = "seat_alarm_receipts"
    private const val KEY_PENDING = "pending"
    private const val MAX_PENDING = 50
    private val RETRY_DELAYS_MS = listOf(0L, 5_000L, 30_000L)

    // 知らせの失敗でプロセスを落とすと、警報まで止まる
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, e -> Log.e(TAG, "receipts failed", e) },
    )
    private val inFlight = mutableSetOf<SeatAlarmReceipt>()

    fun report(ctx: Context, deliveryId: String?, event: String, priority: String?, elapsedAt: Long) {
        if (deliveryId.isNullOrEmpty()) return
        val app = ctx.applicationContext
        scope.launch {
            val receipt = SeatAlarmReceipt(deliveryId, event, priority, elapsedAt, bootCount(app))
            synchronized(this@SeatAlarmReceipts) {
                val pending = load(app)
                if (receipt in pending) return@launch
                save(app, (pending + receipt).takeLast(MAX_PENDING))
                inFlight += receipt
            }
            send(app, receipt, RETRY_DELAYS_MS)
        }
    }

    /** 前に送れなかったものを 1 回ずつ送る */
    fun flush(ctx: Context) {
        val app = ctx.applicationContext
        scope.launch {
            val waiting = synchronized(this@SeatAlarmReceipts) {
                (load(app) - inFlight).also { inFlight += it }
            }
            waiting.forEach { send(app, it, listOf(0L)) }
        }
    }

    private suspend fun send(ctx: Context, receipt: SeatAlarmReceipt, delays: List<Long>) {
        try {
            for (wait in delays) {
                delay(wait)
                if (!put(ctx, receipt)) continue
                synchronized(this) { save(ctx, load(ctx) - receipt) }
                return
            }
        } finally {
            synchronized(this) { inFlight -= receipt }
        }
    }

    /** 片付いたら true (送れた・送っても無駄)。false なら残す */
    private fun put(ctx: Context, receipt: SeatAlarmReceipt): Boolean {
        val deviceId = ctx.getSharedPreferences("device_settings", Context.MODE_PRIVATE).getString("device_id", null)
        if (deviceId.isNullOrEmpty()) return true
        return try {
            val token = DeviceToken.get(ctx)
            val conn = URL("${EnvironmentStore.apiBase(ctx)}/api/devices/seat-alarm-receipt")
                .openConnection() as HttpURLConnection
            try {
                conn.requestMethod = "PUT"
                conn.setRequestProperty("Content-Type", "application/json")
                token?.let { conn.setRequestProperty("Authorization", "Bearer $it") }
                conn.connectTimeout = 5000
                conn.readTimeout = 5000
                conn.doOutput = true
                // 鍵を取る時間も経過に入れるため、送る直前に測る
                val elapsed = receipt.elapsed(SystemClock.elapsedRealtime(), bootCount(ctx)) ?: return true
                val body = JSONObject()
                    .put("delivery_id", receipt.deliveryId)
                    .put("device_id", deviceId)
                    .put("event", receipt.event)
                    .put("elapsed_ms", elapsed)
                receipt.priority?.let { body.put("priority", it) }
                conn.outputStream.use { it.write(body.toString().toByteArray()) }
                val code = conn.responseCode
                Log.i(TAG, "receipt ${receipt.event}: HTTP $code")
                // 400・404・422 は中身がサーバーの記録や形と合わないので、送り直しても通らない
                code in 200..299 || code == 400 || code == 404 || code == 422
            } finally {
                conn.disconnect()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "receipt ${receipt.event} failed", e)
            false
        }
    }

    private fun bootCount(ctx: Context) =
        Settings.Global.getInt(ctx.contentResolver, Settings.Global.BOOT_COUNT, 0)

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun load(ctx: Context): List<SeatAlarmReceipt> = try {
        val array = JSONArray(prefs(ctx).getString(KEY_PENDING, null) ?: "[]")
        (0 until array.length()).map { i ->
            val o = array.getJSONObject(i)
            SeatAlarmReceipt(
                o.getString("delivery_id"),
                o.getString("event"),
                if (o.has("priority")) o.getString("priority") else null,
                o.getLong("elapsed_at"),
                o.getInt("boot"),
            )
        }
    } catch (e: JSONException) {
        Log.e(TAG, "receipts unreadable", e)
        emptyList()
    }

    private fun save(ctx: Context, receipts: List<SeatAlarmReceipt>) {
        val array = JSONArray()
        receipts.forEach {
            array.put(
                JSONObject().put("delivery_id", it.deliveryId).put("event", it.event).put("priority", it.priority)
                    .put("elapsed_at", it.elapsedAt).put("boot", it.boot),
            )
        }
        prefs(ctx).edit().putString(KEY_PENDING, array.toString()).apply()
    }
}
