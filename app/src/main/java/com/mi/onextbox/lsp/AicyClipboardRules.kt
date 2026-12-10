package com.mi.onextbox.lsp

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle

/**
 * Clipboard classification for the three scenes that need no system capability probing:
 * web links, phone numbers and appointment-like date/time text.
 *
 * The rules are intentionally conservative: a false suggestion is worse than a missing one, so
 * every branch requires a complete match and rejects anything longer than [MAX_LENGTH].
 */
internal object AicyClipboardRules {
    /** Clipboards holding paragraphs are never classified. */
    const val MAX_LENGTH = 512

    enum class Kind(val sceneKey: String) {
        WebLink("suggestion_clipboard"),
        Phone("suggestion_phone"),
        Calendar("suggestion_calendar"),
    }

    data class Match(val kind: Kind, val value: String)

    private val phonePattern = Regex("""^\+?[0-9][0-9 ()\-]{4,18}[0-9]$""")

    private val dateTimeFormats = listOf(
        "uuuu-M-d H:m" to true,
        "uuuu/M/d H:m" to true,
        "uuuu.M.d H:m" to true,
        "uuuu年M月d日 H:m" to true,
        "uuuu年M月d日 H时m分" to true,
        "M月d日 H:m" to true,
        "M月d日 H时m分" to true,
        "uuuu-M-d" to false,
        "uuuu/M/d" to false,
        "uuuu年M月d日" to false,
    )

    fun classify(raw: CharSequence?, now: LocalDateTime = LocalDateTime.now()): Match? {
        val text = raw?.toString()?.trim().orEmpty()
        if (text.isEmpty() || text.length > MAX_LENGTH) return null
        webLink(text)?.let { return Match(Kind.WebLink, it) }
        phone(text)?.let { return Match(Kind.Phone, it) }
        if (isAppointment(text, now)) return Match(Kind.Calendar, text)
        return null
    }

    /** Only a bare link is classified; sentences that merely contain a link are ignored. */
    fun webLink(text: String): String? {
        if (text.any { it.isWhitespace() }) return null
        val uri = runCatching { java.net.URI(text) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") return null
        if (uri.host.isNullOrBlank()) return null
        return text
    }

    /** Digits-only formats; separators are limited so that prose does not match. */
    fun phone(text: String): String? {
        if (!phonePattern.matches(text)) return null
        val digits = text.count { it.isDigit() }
        if (digits < 5 || digits > 15) return null
        // A date such as 2026-12-10 has 8 digits and no leading plus: reject it here.
        if (text.count { it == '-' } >= 2) return null
        return text
    }

    /** Requires a future, complete date (or time-only text with a date given by [now]). */
    fun isAppointment(text: String, now: LocalDateTime = LocalDateTime.now()): Boolean {
        if (text.any { it == '\n' }) return false
        for ((pattern, hasTime) in dateTimeFormats) {
            val formatter = DateTimeFormatter.ofPattern(pattern, java.util.Locale.CHINA)
                .withResolverStyle(ResolverStyle.STRICT)
            val parsed = runCatching {
                if (hasTime) parseDateTime(text, pattern, formatter, now)
                else LocalDateTime.of(LocalDate.parse(text, formatter), LocalTime.MIDNIGHT)
            }.getOrNull() ?: continue
            if (parsed.isAfter(now.minusMinutes(1))) return true
        }
        return false
    }

    private fun parseDateTime(
        text: String,
        pattern: String,
        formatter: DateTimeFormatter,
        now: LocalDateTime,
    ): LocalDateTime {
        // Month/day-only patterns inherit the current year.
        val withYear = if (pattern.startsWith("uuuu")) text else "${now.year}-$text"
        val effectivePattern = if (pattern.startsWith("uuuu")) pattern else "uuuu-$pattern"
        val effectiveFormatter = if (pattern.startsWith("uuuu")) formatter
        else DateTimeFormatter.ofPattern(effectivePattern, java.util.Locale.CHINA)
            .withResolverStyle(ResolverStyle.STRICT)
        return LocalDateTime.parse(withYear, effectiveFormatter)
    }
}
