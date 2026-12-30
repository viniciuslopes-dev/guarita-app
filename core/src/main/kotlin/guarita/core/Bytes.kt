package guarita.core

import java.security.MessageDigest

internal fun ByteArray.u8(at: Int) = this[at].toInt() and 0xFF
internal fun ByteArray.u16(at: Int) = u8(at) or (u8(at + 1) shl 8)
internal fun ByteArray.i32(at: Int) = u16(at) or (u16(at + 2) shl 16)
internal fun ByteArray.put16(at: Int, v: Int) { this[at] = v.toByte(); this[at + 1] = (v shr 8).toByte() }
internal fun ByteArray.put32(at: Int, v: Int) { put16(at, v); put16(at + 2, v ushr 16) }
internal fun ByteArray.text(at: Int, max: Int): String {
    var end = at
    while (end < at + max && end < size && this[end] != 0.toByte()) end++
    return String(this, at, end - at, Charsets.US_ASCII)
}
internal fun ByteArray.putText(at: Int, value: String, max: Int) {
    val raw = value.toByteArray(Charsets.US_ASCII)
    require(raw.size < max) { "texto longo demais" }
    raw.copyInto(this, at)
}

/** Resumo de senha exigido pelas cameras (MD5 dobrado em 8 caracteres). */
fun passwordDigest(password: String): String {
    val alphabet = ('0'..'9') + ('A'..'Z') + ('a'..'z')
    val md5 = MessageDigest.getInstance("MD5").digest(password.toByteArray())
    return (0 until 8).joinToString("") { alphabet[(md5.u8(it * 2) + md5.u8(it * 2 + 1)) % 62].toString() }
}

enum class Failure { OFFLINE, WRONG_LOGIN, LOCKED, TIMEOUT, LOST, REJECTED }
class CameraException(val failure: Failure, message: String, val code: Int = 0) : java.io.IOException(message)
