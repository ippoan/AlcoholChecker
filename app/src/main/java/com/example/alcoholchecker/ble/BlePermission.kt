package com.example.alcoholchecker.ble

/**
 * Bluetooth の許可の画面の結果を、許可されたと扱ってよいか。
 *
 * ほかの許可の画面と重なるなどで取りやめになると、結果は空で返る。空は「すべて許可」ではない。
 */
fun isBleGranted(result: Map<String, Boolean>): Boolean = result.isNotEmpty() && result.values.all { it }
