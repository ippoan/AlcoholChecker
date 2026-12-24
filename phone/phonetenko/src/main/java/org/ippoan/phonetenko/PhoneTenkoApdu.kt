package org.ippoan.phonetenko

/**
 * 携帯を点呼端末の読み取り機にかざしたときの命令と答えの形 (ippoan/alc-app#1250)。
 * Android にもアプリのほかの部分にも依存しない。
 */
internal object PhoneTenkoApdu {
    sealed class Command {
        /** この AID の SELECT。[OK] を返す。 */
        object Select : Command()

        /** 値と乱数への署名の求め。[answer] を返す。 */
        class Sign(val value: ByteArray, val nonce: ByteArray) : Command()

        /** 受けられない命令。[response] をそのまま返す。 */
        class Reject(val response: ByteArray) : Command()
    }

    private val AID = bytes(0xF0, 0x41, 0x4C, 0x43, 0x48, 0x43, 0x45, 0x02)
    private val SELECT_HEADER = bytes(0x00, 0xA4, 0x04, 0x00)
    private val SIGN_HEADER = bytes(0x80, 0x10, 0x00, 0x00)
    private const val HEADER_LENGTH = 4

    val OK = bytes(0x90, 0x00)

    /** 登録が無い・鍵が使えない。 */
    val NOT_READY = bytes(0x69, 0x85)
    private val WRONG_DATA = bytes(0x6A, 0x80)
    private val UNKNOWN_COMMAND = bytes(0x6D, 0x00)

    /** [selected] は、この接続で SELECT を受けた後かどうか。 */
    fun parse(apdu: ByteArray?, selected: Boolean): Command {
        if (apdu == null || apdu.size < HEADER_LENGTH) return Command.Reject(UNKNOWN_COMMAND)
        val header = apdu.copyOf(HEADER_LENGTH)
        return when {
            header.contentEquals(SELECT_HEADER) ->
                if (data(apdu, AID.size)?.contentEquals(AID) == true) Command.Select
                else Command.Reject(WRONG_DATA)
            header.contentEquals(SIGN_HEADER) && selected -> {
                val valueLength = PhoneTenkoProtocol.VALUE_LENGTH
                val data = data(apdu, valueLength + PhoneTenkoProtocol.NONCE_LENGTH)
                if (data == null) Command.Reject(WRONG_DATA)
                else Command.Sign(data.copyOf(valueLength), data.copyOfRange(valueLength, data.size))
            }
            else -> Command.Reject(UNKNOWN_COMMAND)
        }
    }

    /** 暗号化した状態 1 + 署名の先頭 12 + 90 00。[hmac] は携帯の鍵の HMAC-SHA256。 */
    fun answer(command: Command.Sign, status: Byte, hmac: (ByteArray) -> ByteArray): ByteArray {
        val sealed = PhoneTenkoProtocol.sealStatus(command.value, status, command.nonce, hmac)
        return byteArrayOf(sealed.status) + sealed.mac + OK
    }

    /** ヘッダーと長さの後の [length] バイト。末尾の Le は有っても無くてもよい。長さが違えば null。 */
    private fun data(apdu: ByteArray, length: Int): ByteArray? {
        val start = HEADER_LENGTH + 1
        val end = start + length
        if (apdu.size != end && apdu.size != end + 1) return null
        if (apdu[HEADER_LENGTH].toInt() != length) return null
        return apdu.copyOfRange(start, end)
    }

    private fun bytes(vararg values: Int): ByteArray = ByteArray(values.size) { values[it].toByte() }
}
