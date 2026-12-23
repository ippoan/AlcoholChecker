package org.ippoan.employee

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.util.Log
import androidx.credentials.DigitalCredential
import androidx.credentials.ExperimentalDigitalCredentialApi
import androidx.credentials.registry.provider.RegisterCreationOptionsRequest
import androidx.credentials.registry.provider.RegistryManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.ippoan.phonetenko.PhoneTenkoOffer
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Chrome の登録の申し出の「保存先」に、このアプリが出るようにする。覚えるのは Google Play 開発者サービスで、
 * アプリを一度開けば残る。どの申し出に出すかは issuance_matcher.wasm が発行元で決める。
 */
object IssuanceRegistry {
    private const val TAG = "IssuanceRegistry"
    private const val ICON_PX = 96

    /** 登録できなかった理由。まだ・できたなら null */
    @Volatile
    var failed: String? = null
        private set

    @OptIn(ExperimentalDigitalCredentialApi::class)
    fun register(context: Context, onDone: () -> Unit) {
        val c = context.applicationContext
        CoroutineScope(Dispatchers.Default).launch {
            failed = try {
                RegistryManager.create(c).registerCreationOptions(object : RegisterCreationOptionsRequest(
                    creationOptions = options(icon(c), c.getString(R.string.app_name)),
                    matcher = c.assets.open("issuance_matcher.wasm").use { it.readBytes() },
                    type = DigitalCredential.TYPE_DIGITAL_CREDENTIAL,
                    id = "employee-phone"
                ) {})
                Log.i(TAG, "保存先に出す用意ができた")
                null
            } catch (e: Exception) { // Play 開発者サービスが無い・古い など
                Log.w(TAG, "保存先に出す用意ができない", e)
                e.javaClass.simpleName
            }
            launch(Dispatchers.Main) { onDone() }
        }
    }

    /** matcher が読む形: JSON の位置 (4 バイト、little endian) + アイコン + JSON */
    private fun options(icon: ByteArray, title: String): ByteArray {
        val json = JSONObject()
            .put("display", JSONObject()
                .put("title", title)
                .put("subtitle", "この携帯を社員証の代わりに使えるようにします")
                .put("icon", JSONObject().put("start", 4).put("length", icon.size)))
            .put("capabilities", JSONObject().put(PhoneTenkoOffer.ISSUER, JSONObject()))
        val offset = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(4 + icon.size).array()
        // matcher は C の文字列として読むので、終わりの 0 を付ける
        return offset + icon + json.toString().toByteArray() + 0
    }

    private fun icon(context: Context): ByteArray {
        val bitmap = Bitmap.createBitmap(ICON_PX, ICON_PX, Bitmap.Config.ARGB_8888)
        context.packageManager.getApplicationIcon(context.packageName).apply {
            setBounds(0, 0, ICON_PX, ICON_PX)
            draw(Canvas(bitmap))
        }
        return ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
    }
}
