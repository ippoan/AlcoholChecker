package org.ippoan.employee

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.ContactsContract
import org.ippoan.phonetenko.PhoneTenko
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** 会社の連絡先 1 人。[kana] はフリガナ、[loginId] は LINE WORKS のログイン ID (どちらも無い人は null) */
data class Contact(val name: String, val kana: String?, val loginId: String?, val phones: List<String>) {
    /** 名前・フリガナ (ひらがなでもよい。姓と名の間の空白は無くてもよい) か、番号の一部で探す */
    fun matches(query: String): Boolean {
        val q = plain(query).filterNot { it == '-' }
        return plain(name).contains(q) || kana?.let { plain(it).contains(q) } == true || phones.any { it.contains(q) }
    }

    private companion object {
        /** 空白を落とし、ひらがなをカタカナに、英字を小文字に揃える */
        fun plain(text: String) = text.filterNot { it.isWhitespace() }.lowercase()
            .map { if (it in 'ぁ'..'ゖ') it + ('ァ' - 'ぁ') else it }.joinToString("")
    }
}

/**
 * 会社の連絡先。登録した会社のサーバー (案内の `contacts`) が、登録した携帯の署名を毎回確かめて返す。
 * 控え ([ContactsStore]) があれば画面はそれで出し、サーバーには裏で確かめる。番号と名前はログに出さない。
 */
object Contacts {
    private const val TIMEOUT_MS = 20_000

    /** LINE WORKS のアプリ (https://line.worksmobile.com/.well-known/assetlinks.json にある日本向けの物) */
    private const val LINE_WORKS = "com.gworks.oneapp.works"

    /** 登録が取り消されている。会社が連絡先をやめたときも同じ扱い (控えを消す) */
    class NotRegistered : IOException("登録が無い")

    /** 控えの連絡先。まだ無ければ null。メインスレッドの外で呼ぶ */
    fun saved(context: Context): List<Contact>? =
        ContactsStore.load(context)?.let { json -> runCatching { parse(json) }.getOrNull() }

    /** この携帯を登録した本人の名前。控えに無ければサーバーに聞き、分からなければ null。メインスレッドの外で呼ぶ */
    fun ownerName(context: Context): String? {
        val saved = { ContactsStore.load(context)?.let(::parseOwner) }
        return saved() ?: runCatching { sync(context) }.let { saved() }
    }

    /**
     * サーバーに確かめ、変わっていたら控えを入れ替えてその連絡先を返す。変わっていなければ null。
     * 登録が取り消されていたら控えも消す。メインスレッドの外で呼ぶ
     */
    @Throws(IOException::class)
    fun sync(context: Context): List<Contact>? {
        val fetched = try {
            fetch(context)
        } catch (e: NotRegistered) {
            forget(context)
            throw e
        }
        val saved = ContactsStore.load(context)
        val json: String
        val contacts: List<Contact>
        try {
            json = keepOwner(fetched, saved)
            if (json == saved) return null
            contacts = parse(json)
        } catch (e: JSONException) {
            throw IOException("連絡先の応答の形が違う", e)
        }
        ContactsStore.save(context, json)
        ContactsSyncJob.schedule(context)
        return contacts
    }

    /** 登録を消した・取り消された */
    fun forget(context: Context) {
        ContactsStore.clear(context)
        ContactsSyncJob.cancel(context)
    }

    @Throws(IOException::class)
    private fun fetch(context: Context): String {
        val proof = PhoneTenko.supportProof(context) ?: throw NotRegistered()
        val endpoint = proof.site.contacts ?: throw NotRegistered()
        val connection = URL(endpoint).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.instanceFollowRedirects = false
            connection.connectTimeout = TIMEOUT_MS
            connection.readTimeout = TIMEOUT_MS
            connection.useCaches = false
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.outputStream.use { it.write(proof.json.toByteArray()) }
            when (val status = connection.responseCode) {
                200 -> return connection.inputStream.use { it.readBytes() }.toString(Charsets.UTF_8)
                401 -> throw NotRegistered()
                else -> throw IOException("HTTP $status")
            }
        } finally {
            connection.disconnect()
        }
    }

    internal fun parse(json: String): List<Contact> {
        val rows = JSONObject(json).getJSONArray("contacts")
        return (0 until rows.length()).map { i ->
            val row = rows.getJSONObject(i)
            val phones = row.getJSONArray("phones")
            Contact(
                row.getString("name"),
                if (row.isNull("kana")) null else row.getString("kana"),
                if (row.isNull("login_id")) null else row.getString("login_id"),
                (0 until phones.length()).map(phones::getString)
            )
        }
    }

    /** 登録した本人の名前は、最初に受け取った物を登録を消すまで変えない (ユーザーの決定 2026-12-24)。連絡先だけを新しくする */
    @Throws(JSONException::class)
    internal fun keepOwner(json: String, saved: String?): String {
        val name = saved?.let(::parseOwner) ?: return json
        if (name == parseOwner(json)) return json
        return JSONObject(json).put("owner", JSONObject().put("name", name)).toString()
    }

    /** 応答の `owner.name`。送らない会社・形が違うときは null */
    internal fun parseOwner(json: String): String? =
        runCatching { JSONObject(json).getJSONObject("owner").getString("name") }.getOrNull()?.takeIf { it.isNotBlank() }

    /**
     * LINE WORKS の 1 対 1 のトークルームを開く App Link
     * (https://developers.worksmobile.com/jp/docs/applink の「メッセージ送信」。18 = v3.0 以降)。
     * callbackMainYn=N は、戻ったときに LINE WORKS の最初の画面でなくこのアプリに戻す指定
     */
    internal fun talkUrl(loginId: String) = "https://line.worksmobile.com/message/send?version=18&emailList=" +
        URLEncoder.encode(loginId, "UTF-8") + "&callbackMainYn=N"

    /** アプリを名指しする。名指ししないと、携帯の「対応リンク」の設定しだいでブラウザが開き、案内のページで止まる */
    fun talkIntent(loginId: String): Intent =
        Intent(Intent.ACTION_VIEW, Uri.parse(talkUrl(loginId))).setPackage(LINE_WORKS)

    /** 番号を入れた電話のアプリを開く。発信は本人が押すので、電話をかける許可は要らず、押し間違いでもかからない */
    fun dialIntent(phone: String) = Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", phone, null))

    /** 携帯の「連絡先に追加」の画面。保存は本人が押すので、電話帳を読み書きする許可は要らない */
    fun saveIntent(contact: Contact) =
        Intent(Intent.ACTION_INSERT, ContactsContract.Contacts.CONTENT_URI).apply {
            putExtra(ContactsContract.Intents.Insert.NAME, contact.name)
            contact.kana?.let { putExtra(ContactsContract.Intents.Insert.PHONETIC_NAME, it) }
            val keys = listOf(ContactsContract.Intents.Insert.PHONE, ContactsContract.Intents.Insert.SECONDARY_PHONE)
            keys.zip(contact.phones).forEach { (key, phone) -> putExtra(key, phone) }
            // 保存した後、このアプリに戻る
            putExtra("finishActivityOnSaveCompleted", true)
        }
}
