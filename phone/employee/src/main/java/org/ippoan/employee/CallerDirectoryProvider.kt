package org.ippoan.employee

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.ContactsContract.Directory
import android.provider.ContactsContract.PhoneLookup
import android.util.Log

/**
 * 電話のアプリが着信の番号を調べるとき、OS の連絡先を通して「この番号は誰か」を聞きに来る口 (ContactsContract.Directory)。
 * 答えた名前は、電話のアプリが着信の画面そのものに出す。聞きに来るかは電話のアプリしだいなので、[CallerBand] と両方で出す。
 *
 * ★ 番号 1 つにだけ答える。連絡先の検索や一覧には何も返さない (連絡先の許可を持つほかのアプリからも聞けるため)。
 *   番号と名前はログに出さない
 */
class CallerDirectoryProvider : ContentProvider() {
    override fun onCreate() = true

    override fun query(
        uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?
    ): Cursor {
        val context = requireNotNull(context)
        val path = uri.pathSegments
        return when (path.firstOrNull()) {
            "directories" -> {
                val name = context.getString(R.string.app_name)
                row(projection ?: DIRECTORY_COLUMNS) {
                    when (it) {
                        Directory.ACCOUNT_NAME, Directory.DISPLAY_NAME -> name
                        Directory.ACCOUNT_TYPE -> context.packageName
                        Directory.TYPE_RESOURCE_ID -> R.string.app_name
                        Directory.EXPORT_SUPPORT -> Directory.EXPORT_SUPPORT_NONE
                        Directory.SHORTCUT_SUPPORT -> Directory.SHORTCUT_SUPPORT_NONE
                        Directory.PHOTO_SUPPORT -> Directory.PHOTO_SUPPORT_NONE
                        else -> null
                    }
                }
            }
            "phone_lookup" -> {
                val number = path.getOrNull(1).orEmpty()
                // 本人が「使う」を選ぶまでは答えない (ストアの説明とプライバシーポリシーの約束)
                val contact = if (CallerNameService.isChosen(context)) {
                    Contacts.saved(context)?.let { CallerNameService.findCaller(it, number) }
                } else null
                // 聞いてきたアプリ。OS の連絡先が付ける
                val caller = uri.getQueryParameter(Directory.CALLER_PACKAGE_PARAM_KEY)
                Log.i(TAG, "番号の問い合わせ (見つかった=${contact != null} 相手=$caller)")
                if (contact != null && caller != null && caller == CallerNameService.dialer(context)) CallerNameService.answeredDialer(context, number)
                val columns = projection ?: LOOKUP_COLUMNS
                if (contact == null) MatrixCursor(columns)
                else row(columns) {
                    when (it) {
                        PhoneLookup._ID, PhoneLookup.CONTACT_ID -> 1L
                        PhoneLookup.LOOKUP_KEY -> "caller"
                        PhoneLookup.DISPLAY_NAME -> context.getString(R.string.caller_by_dialer, contact.name)
                        PhoneLookup.NUMBER -> number
                        else -> null
                    }
                }
            }
            else -> MatrixCursor(projection ?: LOOKUP_COLUMNS)
        }
    }

    private fun row(columns: Array<out String>, value: (String) -> Any?) =
        MatrixCursor(columns, 1).apply { addRow(columns.map(value).toTypedArray()) }

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()

    private companion object {
        const val TAG = "CallerDirectory"
        val DIRECTORY_COLUMNS = arrayOf(
            Directory.ACCOUNT_NAME, Directory.ACCOUNT_TYPE, Directory.DISPLAY_NAME, Directory.TYPE_RESOURCE_ID,
            Directory.EXPORT_SUPPORT, Directory.SHORTCUT_SUPPORT, Directory.PHOTO_SUPPORT
        )
        val LOOKUP_COLUMNS = arrayOf(PhoneLookup._ID, PhoneLookup.DISPLAY_NAME, PhoneLookup.NUMBER)
    }
}
