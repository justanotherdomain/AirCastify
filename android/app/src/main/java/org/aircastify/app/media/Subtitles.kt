package org.aircastify.app.media

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.util.Locale

/** Turns a subtitle file into UTF-8, the only encoding this ffmpeg reads. It drops lines it cannot read without a word. */
internal fun decodeSubtitles(data: ByteArray, locale: Locale = Locale.getDefault()): String {
    val mark = when {
        data.startsWith(0xEF, 0xBB, 0xBF) -> 3 to Charsets.UTF_8
        data.startsWith(0xFF, 0xFE) -> 2 to Charsets.UTF_16LE
        data.startsWith(0xFE, 0xFF) -> 2 to Charsets.UTF_16BE
        // UTF-16 without a mark
        data.size > 1 && data[1] == 0.toByte() -> 0 to Charsets.UTF_16LE
        data.size > 1 && data[0] == 0.toByte() -> 0 to Charsets.UTF_16BE
        else -> null
    }
    if (mark != null) return String(data, mark.first, data.size - mark.first, mark.second)
    val old = legacyCharset(locale)
    return listOf(Charsets.UTF_8, old, charset("windows-1252")).firstNotNullOfOrNull { strictly(data, it) } ?: String(data, old)
}

private fun ByteArray.startsWith(vararg start: Int) = size >= start.size && start.indices.all { this[it] == start[it].toByte() }

private fun strictly(data: ByteArray, charset: Charset) =
    try { charset.newDecoder().decode(ByteBuffer.wrap(data)).toString() } catch (_: CharacterCodingException) { null }

/** What Windows used for the phone's language, which is most likely the language of the subtitles too. */
private fun legacyCharset(locale: Locale) = charset(when (locale.language) {
    "ru", "uk", "be", "bg", "sr", "mk", "kk", "ky", "mn" -> "windows-1251"
    "pl", "cs", "sk", "hu", "sl", "hr", "bs", "ro", "sq" -> "windows-1250"
    "el" -> "windows-1253"
    "tr", "az" -> "windows-1254"
    "he", "iw", "yi", "ji" -> "windows-1255"
    "ar", "fa", "ur", "ps", "ug" -> "windows-1256"
    "et", "lv", "lt" -> "windows-1257"
    "vi" -> "windows-1258"
    "th" -> "TIS-620"
    "zh" -> if (locale.script == "Hant" || locale.country in listOf("TW", "HK", "MO")) "Big5" else "GB18030"
    "ja" -> "Shift_JIS"
    "ko" -> "EUC-KR"
    else -> "windows-1252"
})
