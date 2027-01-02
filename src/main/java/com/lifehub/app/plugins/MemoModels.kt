package com.lifehub.app.plugins

import kotlinx.serialization.Serializable
import java.time.LocalDate
import java.time.LocalTime

internal const val DEFAULT_PRIORITY = 3
internal const val DEFAULT_EMOJI = "📝"
internal val MEMO_EMOJIS = listOf(
    "📝", "📌", "📚", "💼", "🏃", "🛒", "🎯", "💡", "❤️", "🍳",
    "🧹", "🛏️", "🚿", "🧺", "🐶", "🐱", "👶", "🎓", "🏋️", "🧘",
    "💊", "🏥", "💰", "🧾", "📞", "✈️", "🚗", "🏠", "🛠️", "🎨",
    "🎮", "🎵", "🎬", "📷", "🌱", "🌷", "☕", "🍺", "🎁", "⭐",
)

/**
 * 任务清单（原备忘录）：
 * - 可选截止日期；未设置截止日期视为日常任务
 * - 优先级 1..5，紧急指数按截止时间与优先级计算
 * - 左滑删除到回收站、右滑完成任务，删除保留 30 天
 * - 日常任务点击一次提升一档倍率
 */
/** 重复规则：不重复 / 每天 / 每周 / 每月。 */
internal const val REPEAT_NONE: String = "none"
internal const val REPEAT_DAILY: String = "daily"
internal const val REPEAT_WEEKLY: String = "weekly"
internal const val REPEAT_MONTHLY: String = "monthly"
internal val REPEAT_RULES: Set<String> = setOf(
    REPEAT_NONE,
    REPEAT_DAILY,
    REPEAT_WEEKLY,
    REPEAT_MONTHLY,
)

@Serializable
internal data class Subtask(
    val id: String,
    val title: String,
    val done: Boolean = false,
)

@Serializable
internal data class MemoEntry(
    val id: String,
    val title: String,
    val body: String = "",
    val pinned: Boolean = false,
    val priority: Int = DEFAULT_PRIORITY,
    val emoji: String = DEFAULT_EMOJI,
    val deadline: String? = null,
    val multiplier: Int = 0,
    val completedAt: Long? = null,
    val createdAt: Long,
    val updatedAt: Long,
    /** 重复规则；旧数据缺省为不重复。 */
    val repeat: String = REPEAT_NONE,
    /** 子任务清单；旧数据缺省为空列表。 */
    val subtasks: List<Subtask> = emptyList(),
    /** 单次提醒时间（毫秒时间戳）；null 表示不提醒。 */
    val remindAt: Long? = null,
    /** 已发送提醒的时间戳；非 null 表示本次提醒已触发，避免重复通知。 */
    val remindedAt: Long? = null,
    /** 重复任务完成后生成的下一期任务 ID；用于保证完成逻辑幂等。 */
    val spawnedNextId: String? = null,
)

@Serializable
internal data class TrashEntry(
    val memo: MemoEntry,
    val deletedAt: Long,
)

internal data class QuickAddResult(
    val title: String,
    val deadline: LocalDate?,
    val priority: Int,
    /** 快速添加中解析出的具体时刻（例如 18:00、9点30），可用于自动创建单次提醒。 */
    val remindTime: LocalTime? = null,
)

/** 提醒内容模式：只提醒最高紧急、只提醒排行前 N 名、两者都要。 */
internal const val REMINDER_MODE_URGENT_ONLY: String = "urgent_only"
internal const val REMINDER_MODE_TOP_N: String = "top_n"
internal const val REMINDER_MODE_URGENT_PLUS_TOP_N: String = "urgent_plus_top_n"
internal val REMINDER_MODES: Set<String> = setOf(
    REMINDER_MODE_URGENT_ONLY,
    REMINDER_MODE_TOP_N,
    REMINDER_MODE_URGENT_PLUS_TOP_N,
)

/** 每日提醒生效日：每天 / 仅工作日（周一至周五） / 仅周末（周六、周日）。 */
internal const val REMINDER_DAYS_EVERYDAY: String = "everyday"
internal const val REMINDER_DAYS_WEEKDAYS: String = "weekdays"
internal const val REMINDER_DAYS_WEEKENDS: String = "weekends"
internal val REMINDER_DAYS_OPTIONS: Set<String> = setOf(
    REMINDER_DAYS_EVERYDAY,
    REMINDER_DAYS_WEEKDAYS,
    REMINDER_DAYS_WEEKENDS,
)

/** 带截止日期任务的默认单次提醒策略（作用于快速添加与 AI 添加）。 */
internal const val DEFAULT_TASK_REMIND_NONE: String = "none"
internal const val DEFAULT_TASK_REMIND_SAME_DAY: String = "same_day"
internal const val DEFAULT_TASK_REMIND_DAY_BEFORE: String = "day_before"
internal val DEFAULT_TASK_REMIND_OPTIONS: Set<String> = setOf(
    DEFAULT_TASK_REMIND_NONE,
    DEFAULT_TASK_REMIND_SAME_DAY,
    DEFAULT_TASK_REMIND_DAY_BEFORE,
)

/** 任务编辑页单次提醒快捷选项。 */
internal const val REMIND_PRESET_NONE: String = "none"
internal const val REMIND_PRESET_DEADLINE_DAY: String = "deadline_day"
internal const val REMIND_PRESET_DEADLINE_BEFORE_1D: String = "deadline_before_1d"
internal const val REMIND_PRESET_TODAY_EVENING: String = "today_evening"
internal const val REMIND_PRESET_TOMORROW_MORNING: String = "tomorrow_morning"
internal const val REMIND_PRESET_CUSTOM: String = "custom"
internal val REMIND_PRESETS: Set<String> = setOf(
    REMIND_PRESET_NONE,
    REMIND_PRESET_DEADLINE_DAY,
    REMIND_PRESET_DEADLINE_BEFORE_1D,
    REMIND_PRESET_TODAY_EVENING,
    REMIND_PRESET_TOMORROW_MORNING,
    REMIND_PRESET_CUSTOM,
)

/** 插件设置；保存在独立集合，单条记录 id 固定为 default。 */
@Serializable
internal data class MemoSettings(
    val enabled: Boolean = false,
    val hour: Int = 9,
    val minute: Int = 0,
    val mode: String = REMINDER_MODE_URGENT_PLUS_TOP_N,
    val topN: Int = 3,
    /** 逾期任务自动完成：下次读取任务时把已过截止日期的未完成任务标记为已完成。 */
    val autoCompleteOverdue: Boolean = false,
    /** 最近一次每日提醒实际发送的本地日期（YYYY-MM-DD），避免与任务提醒合并调度时重复通知。 */
    val lastDailyFiredDate: String? = null,
    /** 每日提醒生效日期（每天 / 仅工作日 / 仅周末）；旧数据缺省为每天。 */
    val scheduleDays: String = REMINDER_DAYS_EVERYDAY,
    /** 新建带截止日期任务时的默认单次提醒（不自动提醒 / 截止当天 / 提前 1 天）。 */
    val defaultTaskRemind: String = DEFAULT_TASK_REMIND_NONE,
)

internal val MemoEntry.deadlineDate: LocalDate?
    get() = deadline
        ?.takeIf { it.isNotBlank() }
        ?.let { runCatching { LocalDate.parse(it) }.getOrNull() }

internal val MemoEntry.isDaily: Boolean
    get() = deadlineDate == null

internal fun normalizeRepeat(value: String?): String =
    value?.takeIf { it in REPEAT_RULES } ?: REPEAT_NONE

internal val MemoEntry.subtaskTotal: Int
    get() = subtasks.size

internal val MemoEntry.subtaskDone: Int
    get() = subtasks.count { it.done }

internal val MemoEntry.subtaskProgress: Float?
    get() = if (subtasks.isEmpty()) null else subtaskDone.toFloat() / subtasks.size

@Serializable
internal data class AiToolReceipt(
    val createdAt: Long,
    val responseJson: String,
)
