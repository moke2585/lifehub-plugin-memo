package com.lifehub.app.plugins

import com.lifehub.app.plugin.runtime.readAllRecords

import com.lifehub.pluginapi.PluginActionContext
import com.lifehub.pluginapi.PluginActionResult
import com.lifehub.pluginapi.PluginDataResult
import com.lifehub.pluginapi.PluginDataTone
import com.lifehub.pluginapi.PluginHostProtocol
import com.lifehub.pluginapi.PluginMetric
import com.lifehub.pluginapi.PluginPageDataContext
import com.lifehub.pluginapi.PluginScheduledNotification
import com.lifehub.pluginapi.PluginStorage
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.Locale

internal fun MemoPlugin.saveSettings(storage: PluginStorage, settings: MemoSettings) {
    val payload = json.encodeToString(settings)
    if (storage.get(SETTINGS_COLLECTION, SETTINGS_RECORD_ID) == null) {
        storage.insert(SETTINGS_COLLECTION, payload, SETTINGS_RECORD_ID)
    } else {
        storage.update(SETTINGS_COLLECTION, SETTINGS_RECORD_ID, payload)
    }
}

/** 设置页的当前值：摘要展示真正有用的提醒状态，控件由 fieldValues 回填后各自触发动作即时保存。 */
internal fun MemoPlugin.loadSettingsSummary(context: PluginPageDataContext): PluginDataResult {
    val storage = context.storage
        ?: return PluginDataResult(
            emptyTitle = "无法加载",
            emptyMessage = "插件未获得私有存储授权",
            isError = true,
        )
    val settings = loadSettings(storage)
    val nowMillis = System.currentTimeMillis()
    val now = Instant.ofEpochMilli(nowMillis)
        .atZone(ZoneId.systemDefault())
        .toLocalDateTime()
    val today = now.toLocalDate()
    val tasks = readAllMemos(storage)
    val schedule = querySchedule(storage, nowMillis)
    val nextLabel = if (schedule.enabled && schedule.nextRunAt > 0L) {
        formatFriendlyReminderTime(schedule.nextRunAt, today)
    } else {
        "未安排"
    }
    val pendingTaskReminders = tasks.count {
        it.completedAt == null && it.remindAt != null && it.remindedAt == null
    }
    val dailyPreviewCount = if (settings.enabled) {
        buildReminderNotification(settings, tasks, today)?.body?.lines()?.size ?: 0
    } else {
        0
    }
    val dailyExpectedLabel = when {
        !settings.enabled -> "已关闭"
        dailyPreviewCount == 0 -> "暂无待办"
        else -> "$dailyPreviewCount 项待办"
    }
    val time = String.format(Locale.CHINA, "%02d:%02d", settings.hour, settings.minute)
    val scheduleDays = normalizeReminderDays(settings.scheduleDays)
    val defaultTaskRemind = normalizeDefaultTaskRemind(settings.defaultTaskRemind)
    return PluginDataResult(
        metrics = listOf(
            PluginMetric(
                label = "下次通知",
                value = nextLabel,
                tone = if (schedule.enabled) PluginDataTone.POSITIVE else PluginDataTone.NEUTRAL,
            ),
            PluginMetric(
                label = "任务单次提醒",
                value = if (pendingTaskReminders > 0) "$pendingTaskReminders 项待发" else "无",
            ),
            PluginMetric(
                label = "每日提醒预计",
                value = dailyExpectedLabel,
            ),
            PluginMetric(
                label = "逾期自动完成",
                value = if (settings.autoCompleteOverdue) "已开启" else "已关闭",
            ),
        ),
        fieldValues = mapOf(
            "remindEnabled" to settings.enabled.toString(),
            "remindDays" to scheduleDays,
            "remindTime" to time,
            "remindTimePreset" to time,
            "remindMode" to settings.mode,
            "remindTopN" to settings.topN.toString(),
            "defaultTaskRemind" to defaultTaskRemind,
            "autoCompleteOverdue" to settings.autoCompleteOverdue.toString(),
        ),
    )
}

internal fun MemoPlugin.normalizeReminderDays(value: String?): String =
    value?.takeIf { it in REMINDER_DAYS_OPTIONS } ?: REMINDER_DAYS_EVERYDAY

internal fun MemoPlugin.normalizeDefaultTaskRemind(value: String?): String =
    value?.takeIf { it in DEFAULT_TASK_REMIND_OPTIONS } ?: DEFAULT_TASK_REMIND_NONE

internal fun MemoPlugin.reminderModeLabel(mode: String): String = when (mode) {
    REMINDER_MODE_URGENT_ONLY -> "最高紧急"
    REMINDER_MODE_TOP_N -> "排行前 N"
    else -> "紧急 + 其余前 N"
}

internal fun MemoPlugin.reminderDaysLabel(days: String): String = when (days) {
    REMINDER_DAYS_WEEKDAYS -> "仅工作日"
    REMINDER_DAYS_WEEKENDS -> "仅周末"
    else -> "每天"
}

internal fun MemoPlugin.defaultTaskRemindLabel(mode: String): String = when (mode) {
    DEFAULT_TASK_REMIND_SAME_DAY -> "截止当天提醒"
    DEFAULT_TASK_REMIND_DAY_BEFORE -> "提前 1 天提醒"
    else -> "不自动提醒"
}

internal fun MemoPlugin.matchesReminderDay(date: LocalDate, scheduleDays: String): Boolean =
    when (normalizeReminderDays(scheduleDays)) {
        REMINDER_DAYS_WEEKDAYS -> date.dayOfWeek != DayOfWeek.SATURDAY &&
            date.dayOfWeek != DayOfWeek.SUNDAY
        REMINDER_DAYS_WEEKENDS -> date.dayOfWeek == DayOfWeek.SATURDAY ||
            date.dayOfWeek == DayOfWeek.SUNDAY
        else -> true
    }

internal fun MemoPlugin.updateSettings(
    context: PluginActionContext,
    transform: (MemoSettings) -> MemoSettings,
    message: (MemoSettings) -> String,
): PluginActionResult {
    val storage = context.storage
        ?: return PluginActionResult.Failure("插件未获得私有存储授权")
    val updated = transform(loadSettings(storage))
    return runCatching {
        saveSettings(storage, updated)
        PluginActionResult.Refresh(message(updated))
    }.getOrElse { error ->
        PluginActionResult.Failure("保存提醒设置失败：${error.message ?: "未知错误"}")
    }
}

internal fun MemoPlugin.setReminderEnabled(context: PluginActionContext): PluginActionResult {
    val enabled = context.request.params["remindEnabled"]?.toBooleanStrictOrNull()
        ?: return PluginActionResult.Failure("提醒开关参数不合法")
    return updateSettings(
        context,
        // 重新开启每日提醒时清掉今日已发标记，若今天的时间还没到则按新设置准时生效。
        transform = {
            it.copy(
                enabled = enabled,
                lastDailyFiredDate = if (enabled) null else it.lastDailyFiredDate,
            )
        },
        message = { updated ->
            if (enabled) {
                val now = LocalDateTime.now()
                val next = nextReminderRunAt(updated, now)
                    ?.let { formatFriendlyReminderTime(it, now.toLocalDate()) }
                if (next != null) "已开启每日提醒 · 下次 $next" else "已开启每日提醒"
            } else {
                "已关闭每日提醒"
            }
        },
    )
}

internal fun MemoPlugin.setReminderTime(context: PluginActionContext): PluginActionResult {
    val raw = context.request.params["remindTime"]?.trim().orEmpty()
    val parsed = parseTimeOfDay(raw)
        ?: return PluginActionResult.Failure("提醒时间格式不正确")
    val formatted = String.format(Locale.CHINA, "%02d:%02d", parsed.hour, parsed.minute)
    return updateSettings(
        context,
        transform = {
            it.copy(
                hour = parsed.hour,
                minute = parsed.minute,
                lastDailyFiredDate = null,
            )
        },
        message = { "提醒时间已设为 $formatted" },
    )
}

internal fun MemoPlugin.setReminderTimePreset(context: PluginActionContext): PluginActionResult {
    val storage = context.storage
        ?: return PluginActionResult.Failure("插件未获得私有存储授权")
    val raw = context.request.params["remindTimePreset"]?.trim().orEmpty()
    val parsed = parseTimeOfDay(raw)
        ?: return PluginActionResult.Failure("常用时段格式不正确")
    val formatted = String.format(Locale.CHINA, "%02d:%02d", parsed.hour, parsed.minute)
    val updated = loadSettings(storage).copy(
        hour = parsed.hour,
        minute = parsed.minute,
        lastDailyFiredDate = null,
    )
    return runCatching {
        saveSettings(storage, updated)
        // 原地替换设置页并同步 remindTime，让时间选择器的显示立刻跟随预设更新。
        PluginActionResult.Navigate(
            PAGE_SETTINGS,
            mapOf(
                "remindTime" to formatted,
                "remindTimePreset" to formatted,
            ),
        )
    }.getOrElse { error ->
        PluginActionResult.Failure("保存提醒时间失败：${error.message ?: "未知错误"}")
    }
}

internal fun MemoPlugin.setReminderDays(context: PluginActionContext): PluginActionResult {
    val days = context.request.params["remindDays"]?.takeIf { it in REMINDER_DAYS_OPTIONS }
        ?: return PluginActionResult.Failure("提醒频率不合法")
    return updateSettings(
        context,
        transform = { it.copy(scheduleDays = days, lastDailyFiredDate = null) },
        message = { "每日提醒频率已设为「${reminderDaysLabel(days)}」" },
    )
}

internal fun MemoPlugin.setReminderMode(context: PluginActionContext): PluginActionResult {
    val mode = context.request.params["remindMode"]?.takeIf { it in REMINDER_MODES }
        ?: return PluginActionResult.Failure("提醒内容不合法")
    return updateSettings(
        context,
        transform = { it.copy(mode = mode) },
        message = { "提醒内容已更新为「${reminderModeLabel(mode)}」" },
    )
}

internal fun MemoPlugin.setReminderTopN(context: PluginActionContext): PluginActionResult {
    val topN = context.request.params["remindTopN"]?.toIntOrNull()
        ?: return PluginActionResult.Failure("排行前几名不合法")
    if (topN !in 1..REMINDER_MAX_TOP_N) {
        return PluginActionResult.Failure("排行前几名必须在 1..$REMINDER_MAX_TOP_N 之间")
    }
    return updateSettings(
        context,
        transform = { it.copy(topN = topN) },
        message = { "已设为前 $topN 名" },
    )
}

internal fun MemoPlugin.setDefaultTaskRemind(context: PluginActionContext): PluginActionResult {
    val mode = context.request.params["defaultTaskRemind"]
        ?.takeIf { it in DEFAULT_TASK_REMIND_OPTIONS }
        ?: return PluginActionResult.Failure("默认提醒选项不合法")
    return updateSettings(
        context,
        transform = { it.copy(defaultTaskRemind = mode) },
        message = { "新建截止任务默认策略已设为「${defaultTaskRemindLabel(mode)}」" },
    )
}

internal fun MemoPlugin.previewReminder(context: PluginActionContext): PluginActionResult {
    val storage = context.storage
        ?: return PluginActionResult.Failure("插件未获得私有存储授权")
    val settings = loadSettings(storage)
    if (!settings.enabled) {
        return PluginActionResult.ShowMessage("每日提醒尚未开启，请先打开上方开关")
    }
    val today = LocalDate.now()
    val tasks = readAllMemos(storage)
    val notification = buildReminderNotification(settings, tasks, today)
        ?: return PluginActionResult.ShowMessage(
            "当前没有符合条件的未完成任务，到点将静默跳过，不会打扰你",
        )
    return PluginActionResult.ShowMessage(
        "【${notification.title}】\n${notification.body}",
    )
}

internal fun MemoPlugin.setAutoCompleteOverdue(context: PluginActionContext): PluginActionResult {
    val enabled = context.request.params["autoCompleteOverdue"]?.toBooleanStrictOrNull()
        ?: return PluginActionResult.Failure("逾期自动完成参数不合法")
    return updateSettings(
        context,
        transform = { it.copy(autoCompleteOverdue = enabled) },
        message = {
            if (enabled) "已开启逾期任务自动完成" else "已关闭逾期任务自动完成"
        },
    )
}

/** 逾期任务自动完成：已过截止日期的未完成任务标记为已完成，返回处理条数。 */
internal fun MemoPlugin.autoCompleteOverdue(storage: PluginStorage, today: LocalDate): Int {
    if (!loadSettings(storage).autoCompleteOverdue) return 0
    val now = System.currentTimeMillis()
    var completed = 0
    storage.readAllRecords(COLLECTION).forEach { record ->
        val memo = runCatching { json.decodeFromString<MemoEntry>(record.payload) }.getOrNull()
            ?: return@forEach
        if (memo.completedAt != null) return@forEach
        val deadline = memo.deadlineDate ?: return@forEach
        if (!deadline.isBefore(today)) return@forEach
        val ok = runCatching {
            completeTaskRecord(storage, memo, now, today)
        }.getOrDefault(false)
        if (ok) {
            completed += 1
        }
    }
    return completed
}

internal fun MemoPlugin.reminderLine(memo: MemoEntry, today: LocalDate): String {
    val deadline = memo.deadlineDate
    val days = deadline?.let { ChronoUnit.DAYS.between(today, it) }
    val tag = when {
        deadline == null -> "日常"
        days != null && days < 0 -> "逾期 ${-days} 天"
        days == 0L -> "今天截止"
        days == 1L -> "明天截止"
        else -> "还剩 $days 天"
    }
    return "$tag · ${memo.title}"
}

internal fun MemoPlugin.readAllMemos(storage: PluginStorage): List<MemoEntry> =
    storage.readAllRecords(COLLECTION).mapNotNull { record ->
        runCatching { json.decodeFromString<MemoEntry>(record.payload) }.getOrNull()
    }

/** 尚未触发的任务级提醒中最早的时间；已过期但未触发的返回 nowMillis 以尽快触发。 */
internal fun MemoPlugin.nextTaskReminderAt(storage: PluginStorage, nowMillis: Long): Long? {
    val earliest = readAllMemos(storage)
        .filter { it.completedAt == null && it.remindAt != null && it.remindedAt == null }
        .mapNotNull { it.remindAt }
        .minOrNull()
        ?: return null
    return maxOf(earliest, nowMillis)
}

internal fun MemoPlugin.isDailyReminderDue(
    settings: MemoSettings,
    now: LocalDateTime,
    firedAt: Long,
): Boolean {
    if (!settings.enabled) return false
    val today = now.toLocalDate()
    if (!matchesReminderDay(today, settings.scheduleDays)) return false
    if (settings.lastDailyFiredDate == today.toString()) return false
    val scheduled = today.atTime(settings.hour, settings.minute)
        .atZone(ZoneId.systemDefault())
        .toInstant()
        .toEpochMilli()
    return firedAt >= scheduled
}

internal fun MemoPlugin.markDueTaskReminders(
    storage: PluginStorage,
    tasks: List<MemoEntry>,
    firedAt: Long,
): List<MemoEntry> {
    val due = tasks.filter { memo ->
        memo.completedAt == null &&
            memo.remindAt != null &&
            memo.remindedAt == null &&
            memo.remindAt <= firedAt
    }
    return due.mapNotNull { memo ->
        val updated = memo.copy(remindedAt = firedAt, updatedAt = firedAt)
        if (storage.update(COLLECTION, memo.id, json.encodeToString(updated))) {
            updated
        } else {
            null
        }
    }
}

internal fun MemoPlugin.buildTaskReminderNotification(
    due: List<MemoEntry>,
    today: LocalDate,
): PluginScheduledNotification? {
    if (due.isEmpty()) return null
    val shown = due.sortedBy { it.remindAt ?: 0L }.take(REMINDER_MAX_ITEMS)
    val title = "任务提醒 · ${due.size} 项"
    val body = shown.joinToString("\n") { reminderLine(it, today) }
    return PluginScheduledNotification(
        title = title.take(PluginHostProtocol.MAX_TITLE_LENGTH),
        body = body.take(PluginHostProtocol.MAX_BODY_LENGTH),
    )
}

internal fun MemoPlugin.combineNotifications(
    taskNotification: PluginScheduledNotification?,
    dailyNotification: PluginScheduledNotification?,
): PluginScheduledNotification? = when {
    taskNotification != null && dailyNotification != null -> PluginScheduledNotification(
        title = "任务提醒".take(PluginHostProtocol.MAX_TITLE_LENGTH),
        body = (taskNotification.body + "\n" + dailyNotification.body)
            .trim()
            .take(PluginHostProtocol.MAX_BODY_LENGTH),
    )

    taskNotification != null -> taskNotification
    else -> dailyNotification
}
