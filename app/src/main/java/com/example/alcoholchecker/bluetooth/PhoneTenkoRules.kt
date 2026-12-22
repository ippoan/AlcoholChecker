package com.example.alcoholchecker.bluetooth

/** チップに触れて答えるとき ([PhoneTenkoTouch]) の判定。Android に頼らず、単体テストで確かめる。 */
internal object PhoneTenkoRules {
    /** 机のチップの NDEF レコードの type。中身に人・端末・会社の情報は入れない。 */
    const val CHIP_MIME = "application/vnd.ippoan.phone-tenko"

    /** 残りがこれを切ってから気付いたら、もう一度出し直す。 */
    private const val EXTEND_MS = 2_000L

    /**
     * @param intentType intent の type。OS がチップで Activity を起こしたときに入る
     * @param recordType 先頭のレコードの MIME。前面の画面には TAG_DISCOVERED で届き、type が入らないので要る
     */
    fun isChip(intentType: String?, recordType: String?): Boolean =
        CHIP_MIME.equals(intentType, ignoreCase = true) || CHIP_MIME.equals(recordType, ignoreCase = true)

    /** 出している (最後に出した) 答え。時刻は SystemClock.elapsedRealtime。 */
    class Answer(val value: ByteArray, val startedAt: Long, val endAt: Long)

    /** 待ち受けが気付いたとき: 答えている途中で、まだ十分残っていれば出し直さない。 */
    fun answersCall(now: Long, last: Answer?): Boolean = last == null || last.endAt - now <= EXTEND_MS

    /**
     * チップに触れて聞いたとき: 前の答えが残っていても出し直す。ただし、触れた後に待ち受けの方が
     * 同じ呼びに答えていたら、二重に答えない。
     */
    fun answersTouch(now: Long, touchedAt: Long, value: ByteArray, last: Answer?): Boolean =
        last == null || last.endAt <= now || last.startedAt < touchedAt || !last.value.contentEquals(value)
}

/**
 * アプリ全体の scan の開始の数。OS は 30 秒に 5 回を超えたアプリの scan を、エラーを返さずに黙らせることがある。
 * 止めるのはチップに触れた分だけで、体温計・血圧計と待ち受けは数えるだけにする。
 */
internal class BleScanBudget {
    private val starts = ArrayDeque<Long>()

    @Synchronized
    fun record(now: Long) {
        starts.addLast(now)
        while (starts.size > OS_LIMIT) starts.removeFirst()
    }

    /** チップの分を始めてよければ数えて true。ほかの scan のために 1 回分を残す。 */
    @Synchronized
    fun tryTouch(now: Long): Boolean {
        if (starts.count { now - it < WINDOW_MS } >= OS_LIMIT - 1) return false
        record(now)
        return true
    }

    companion object {
        private const val OS_LIMIT = 5
        private const val WINDOW_MS = 30_000L
        val shared = BleScanBudget()
    }
}
