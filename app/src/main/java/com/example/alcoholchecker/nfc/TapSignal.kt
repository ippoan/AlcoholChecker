package com.example.alcoholchecker.nfc

/** 試験用 (ippoan/alc-app#1250)。読み取り機とのやり取りの進みを、開いている登録画面に知らせる。main thread だけで使う */
object TapSignal {
    enum class State { WAITING, READING, DONE, FAILED }

    /** 登録画面が見えている間だけ在る。無ければ登録の命令を断る */
    var listener: ((State) -> Unit)? = null
}
