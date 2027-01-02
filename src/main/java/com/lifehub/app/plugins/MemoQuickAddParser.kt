package com.lifehub.app.plugins

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime

internal fun MemoPlugin.parseQuickTimeToken(token: String): LocalTime? {
    Regex("""^(\d{1,2}):(\d{2})$""").matchEntire(token)?.let { match ->
        val h = match.groupValues[1].toIntOrNull() ?: return null
        val m = match.groupValues[2].toIntOrNull() ?: return null
        if (h in 0..23 && m in 0..59) return LocalTime.of(h, m)
        return null
    }
    Regex("""^(\d{1,2})[点时](?:(\d{1,2})分?)?$""").matchEntire(token)?.let { match ->
        val h = match.groupValues[1].toIntOrNull() ?: return null
        val m = match.groupValues[2].takeIf { it.isNotEmpty() }?.toIntOrNull() ?: 0
        if (h in 0..23 && m in 0..59) return LocalTime.of(h, m)
    }
    return null
}

internal fun MemoPlugin.parseDayOfWeek(value: String): DayOfWeek? = when (value) {
    "一" -> DayOfWeek.MONDAY
    "二" -> DayOfWeek.TUESDAY
    "三" -> DayOfWeek.WEDNESDAY
    "四" -> DayOfWeek.THURSDAY
    "五" -> DayOfWeek.FRIDAY
    "六" -> DayOfWeek.SATURDAY
    "日", "天" -> DayOfWeek.SUNDAY
    else -> null
}

internal fun MemoPlugin.resolveMonthDay(today: LocalDate, month: Int, day: Int): LocalDate? =
    runCatching {
        val candidate = LocalDate.of(today.year, month, day)
        if (candidate.isBefore(today)) candidate.plusYears(1) else candidate
    }.getOrNull()
