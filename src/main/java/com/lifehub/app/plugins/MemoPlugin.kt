package com.lifehub.app.plugins

import com.lifehub.app.plugin.runtime.PluginModule
import com.lifehub.app.plugin.runtime.dataSourceKey
import com.lifehub.app.plugin.runtime.readAllRecords

import com.lifehub.pluginapi.PluginAction
import com.lifehub.pluginapi.PluginActionContext
import com.lifehub.pluginapi.PluginActionHandler
import com.lifehub.pluginapi.PluginActionResult
import com.lifehub.pluginapi.PluginAiToolCallRequest
import com.lifehub.pluginapi.PluginAiToolCallResponse
import com.lifehub.pluginapi.PluginAiToolErrorCodes
import com.lifehub.pluginapi.PluginAiToolErrorPayload
import com.lifehub.pluginapi.PluginAiToolResultPayload
import com.lifehub.pluginapi.PluginConfirmDialog
import com.lifehub.pluginapi.PluginDataAction
import com.lifehub.pluginapi.PluginDataItem
import com.lifehub.pluginapi.PluginDataLimits
import com.lifehub.pluginapi.PluginDataResult
import com.lifehub.pluginapi.PluginDataTone
import com.lifehub.pluginapi.PluginHostProtocol
import com.lifehub.pluginapi.PluginMetric
import com.lifehub.pluginapi.PluginPageDataContext
import com.lifehub.pluginapi.PluginPageDataHandler
import com.lifehub.pluginapi.PluginSchedule
import com.lifehub.pluginapi.PluginScheduledNotification
import com.lifehub.pluginapi.PluginScheduledTaskResult
import com.lifehub.pluginapi.PluginStorage
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters
import java.util.Locale
import java.util.UUID
import kotlin.math.ln
import kotlin.math.roundToInt

private const val DEFAULT_PRIORITY = 3
private const val DEFAULT_EMOJI = "📝"
private val MEMO_EMOJIS = listOf(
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

object MemoPlugin : PluginModule {
    const val PLUGIN_ID: String = "com.lifehub.plugin.memo"

    override val pluginId: String = PLUGIN_ID
    const val SOURCE_ENTRIES: String = "memo_entries"
    const val SOURCE_TRASH: String = "memo_trash"
    const val SOURCE_SUMMARY: String = "memo_summary"
    const val SOURCE_SEARCH: String = "memo_search"
    const val SOURCE_SETTINGS: String = "memo_settings"
    const val SOURCE_SUBTASKS: String = "memo_subtasks"

    const val SORT_URGENCY: String = "urgency"
    const val SORT_RECENT: String = "recent"

    const val AI_TOOL_SEARCH_MEMOS: String = "search_memos"
    const val AI_TOOL_ADD_MEMO: String = "add_memo"

    const val FILTER_ALL: String = "all"
    const val FILTER_TODAY: String = "today"
    const val FILTER_WEEK: String = "week"
    const val FILTER_OVERDUE: String = "overdue"
    const val FILTER_DAILY: String = "daily"

    const val TRASH_RETENTION_DAYS: Long = 30

    private const val COLLECTION = "memos"
    private const val TRASH_COLLECTION = "memos_trash"
    private const val SETTINGS_COLLECTION = "memo_settings"
    private const val SETTINGS_RECORD_ID = "default"
    private const val REMINDER_MAX_TOP_N = 5
    private const val REMINDER_MAX_ITEMS = 10
    private const val SUBTASK_MAX_COUNT = 50
    private const val SUBTASK_TITLE_MAX_LENGTH = 100
    private val DEFAULT_REMINDER_TIME: LocalTime = LocalTime.of(9, 0)
    private val EVENING_REMINDER_TIME: LocalTime = LocalTime.of(19, 0)
    /** 允许新设提醒的过去容差（60 秒），避免刚选好当前分钟点保存被误拦。 */
    private const val PAST_REMINDER_GRACE_MILLIS = 60_000L
    /** 滑动完成/删除的触发阈值：行宽 40%，比宿主默认的 60% 更容易触发。 */
    private const val SWIPE_POSITIONAL_THRESHOLD = 0.4f
    private const val PAGE_LIST = "list"
    private const val PAGE_EDIT = "edit"
    private const val PAGE_TRASH = "trash"
    private const val PAGE_SEARCH = "search"
    private const val PAGE_SUBTASKS = "subtasks"
    private const val PAGE_SETTINGS = "settings"

    const val ACTION_SAVE: String = "$PLUGIN_ID.save"
    const val ACTION_QUICK_ADD: String = "$PLUGIN_ID.quick_add"
    const val ACTION_DISCARD: String = "$PLUGIN_ID.discard"
    const val ACTION_DELETE: String = "$PLUGIN_ID.delete"
    const val ACTION_TOGGLE_PIN: String = "$PLUGIN_ID.toggle_pin"
    const val ACTION_SEARCH: String = "$PLUGIN_ID.search"
    const val ACTION_SET_SORT: String = "$PLUGIN_ID.set_sort"
    const val ACTION_SET_FILTER: String = "$PLUGIN_ID.set_filter"
    const val ACTION_COMPLETE: String = "$PLUGIN_ID.complete"
    const val ACTION_REOPEN: String = "$PLUGIN_ID.reopen"
    const val ACTION_INCREMENT_MULTIPLIER: String = "$PLUGIN_ID.increment_multiplier"
    const val ACTION_RESTORE: String = "$PLUGIN_ID.restore"
    const val ACTION_DELETE_FOREVER: String = "$PLUGIN_ID.delete_forever"
    const val ACTION_EMPTY_TRASH: String = "$PLUGIN_ID.empty_trash"
    const val ACTION_SET_REMINDER_ENABLED: String = "$PLUGIN_ID.set_reminder_enabled"
    const val ACTION_SET_REMINDER_TIME: String = "$PLUGIN_ID.set_reminder_time"
    const val ACTION_SET_REMINDER_TIME_PRESET: String = "$PLUGIN_ID.set_reminder_time_preset"
    const val ACTION_SET_REMINDER_DAYS: String = "$PLUGIN_ID.set_reminder_days"
    const val ACTION_SET_REMINDER_MODE: String = "$PLUGIN_ID.set_reminder_mode"
    const val ACTION_SET_REMINDER_TOP_N: String = "$PLUGIN_ID.set_reminder_top_n"
    const val ACTION_SET_DEFAULT_TASK_REMIND: String = "$PLUGIN_ID.set_default_task_remind"
    const val ACTION_PREVIEW_REMINDER: String = "$PLUGIN_ID.preview_reminder"
    const val ACTION_SET_AUTO_COMPLETE_OVERDUE: String = "$PLUGIN_ID.set_auto_complete_overdue"
    const val ACTION_OPEN_SUBTASKS: String = "$PLUGIN_ID.open_subtasks"
    const val ACTION_OPEN_EDIT_FROM_SUBTASKS: String = "$PLUGIN_ID.open_edit_from_subtasks"
    const val ACTION_SAVE_SUBTASK: String = "$PLUGIN_ID.save_subtask"
    const val ACTION_TOGGLE_SUBTASK: String = "$PLUGIN_ID.toggle_subtask"
    const val ACTION_DELETE_SUBTASK: String = "$PLUGIN_ID.delete_subtask"
    const val ACTION_RESTORE_SUBTASK: String = "$PLUGIN_ID.restore_subtask"
    const val ACTION_MOVE_SUBTASK: String = "$PLUGIN_ID.move_subtask"

    /**
     * 会改变提醒/排程的动作；宿主 provider 在这些动作成功后通知宿主重新排程。
     * 任务保存、快速添加、完成、删除、恢复等都会影响任务级单次提醒或重复任务下一期提醒。
     */
    val SCHEDULE_SYNC_ACTION_IDS: Set<String> = setOf(
        ACTION_SET_REMINDER_ENABLED,
        ACTION_SET_REMINDER_TIME,
        ACTION_SET_REMINDER_TIME_PRESET,
        ACTION_SET_REMINDER_DAYS,
        ACTION_SET_REMINDER_MODE,
        ACTION_SET_REMINDER_TOP_N,
        ACTION_SAVE,
        ACTION_QUICK_ADD,
        ACTION_OPEN_SUBTASKS,
        ACTION_COMPLETE,
        ACTION_REOPEN,
        ACTION_DELETE,
        ACTION_RESTORE,
        ACTION_DISCARD,
        ACTION_EMPTY_TRASH,
    )

    private const val MAX_BODY_LENGTH = 5_000
    /** 快速添加输入上限：解析前的原文长度，防止超长粘贴。 */
    private const val MAX_QUICK_LENGTH = 200
    private const val PREVIEW_LENGTH = 60
    private const val AI_QUERY_MAX_LENGTH = 100
    private const val AI_LIMIT_DEFAULT = 10
    private const val AI_LIMIT_MAX = 20
    private const val AI_BODY_PREVIEW_LENGTH = 200
    private const val AI_RECEIPT_COLLECTION = "ai_receipts"
    private const val AI_RECEIPT_TTL_MILLIS = 24L * 60 * 60 * 1000
    private const val DAY_MILLIS = 24L * 60 * 60 * 1000
    private const val TRASH_RETENTION_MILLIS = TRASH_RETENTION_DAYS * DAY_MILLIS

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val monthDayFormatter = DateTimeFormatter.ofPattern("M月d日", Locale.CHINA)
    private val trashDateFormatter = DateTimeFormatter.ofPattern("M月d日", Locale.CHINA)

    private val confirmDeleteForever = PluginConfirmDialog(
        title = "彻底删除",
        message = "删除后无法恢复。",
        confirmLabel = "彻底删除",
        cancelLabel = "取消",
    )
    private val confirmEmptyTrash = PluginConfirmDialog(
        title = "清空回收站",
        message = "将彻底删除回收站中的所有任务，此操作无法恢复。",
        confirmLabel = "清空",
        cancelLabel = "取消",
    )

    override val actionHandlers: Map<String, PluginActionHandler> = mapOf(
        ACTION_SAVE to PluginActionHandler { context -> save(context) },
        ACTION_QUICK_ADD to PluginActionHandler { context -> quickAdd(context) },
        ACTION_DISCARD to PluginActionHandler { context -> discard(context) },
        ACTION_DELETE to PluginActionHandler { context -> moveToTrash(context) },
        ACTION_TOGGLE_PIN to PluginActionHandler { context -> togglePin(context) },
        ACTION_SEARCH to PluginActionHandler { context -> search(context) },
        ACTION_SET_SORT to PluginActionHandler { context -> setSort(context) },
        ACTION_SET_FILTER to PluginActionHandler { context -> setFilter(context) },
        ACTION_COMPLETE to PluginActionHandler { context -> complete(context) },
        ACTION_REOPEN to PluginActionHandler { context -> reopen(context) },
        ACTION_INCREMENT_MULTIPLIER to PluginActionHandler { context ->
            incrementMultiplier(context)
        },
        ACTION_RESTORE to PluginActionHandler { context -> restore(context) },
        ACTION_DELETE_FOREVER to PluginActionHandler { context -> deleteForever(context) },
        ACTION_EMPTY_TRASH to PluginActionHandler { context -> emptyTrash(context) },
        ACTION_SET_REMINDER_ENABLED to PluginActionHandler { context -> setReminderEnabled(context) },
        ACTION_SET_REMINDER_TIME to PluginActionHandler { context -> setReminderTime(context) },
        ACTION_SET_REMINDER_TIME_PRESET to PluginActionHandler { context ->
            setReminderTimePreset(context)
        },
        ACTION_SET_REMINDER_DAYS to PluginActionHandler { context -> setReminderDays(context) },
        ACTION_SET_REMINDER_MODE to PluginActionHandler { context -> setReminderMode(context) },
        ACTION_SET_REMINDER_TOP_N to PluginActionHandler { context -> setReminderTopN(context) },
        ACTION_SET_DEFAULT_TASK_REMIND to PluginActionHandler { context ->
            setDefaultTaskRemind(context)
        },
        ACTION_PREVIEW_REMINDER to PluginActionHandler { context -> previewReminder(context) },
        ACTION_SET_AUTO_COMPLETE_OVERDUE to PluginActionHandler { context ->
            setAutoCompleteOverdue(context)
        },
        ACTION_OPEN_SUBTASKS to PluginActionHandler { context -> openSubtasks(context) },
        ACTION_OPEN_EDIT_FROM_SUBTASKS to PluginActionHandler { context ->
            openEditFromSubtasks(context)
        },
        ACTION_SAVE_SUBTASK to PluginActionHandler { context -> saveSubtask(context) },
        ACTION_TOGGLE_SUBTASK to PluginActionHandler { context -> toggleSubtask(context) },
        ACTION_DELETE_SUBTASK to PluginActionHandler { context -> deleteSubtask(context) },
        ACTION_RESTORE_SUBTASK to PluginActionHandler { context -> restoreSubtask(context) },
        ACTION_MOVE_SUBTASK to PluginActionHandler { context -> moveSubtask(context) },
    )

    override val dataHandlers: Map<String, PluginPageDataHandler> = mapOf(
        dataSourceKey(PLUGIN_ID, SOURCE_ENTRIES) to PluginPageDataHandler { context ->
            loadTasks(context)
        },
        dataSourceKey(PLUGIN_ID, SOURCE_TRASH) to PluginPageDataHandler { context ->
            loadTrash(context)
        },
        dataSourceKey(PLUGIN_ID, SOURCE_SUMMARY) to PluginPageDataHandler { context ->
            loadSummary(context)
        },
        dataSourceKey(PLUGIN_ID, SOURCE_SEARCH) to PluginPageDataHandler { context ->
            searchAll(context)
        },
        dataSourceKey(PLUGIN_ID, SOURCE_SETTINGS) to PluginPageDataHandler { context ->
            loadSettingsSummary(context)
        },
        dataSourceKey(PLUGIN_ID, SOURCE_SUBTASKS) to PluginPageDataHandler { context ->
            loadSubtasks(context)
        },
    )

    /**
     * 执行 AI 工具调用。宿主已完成授权与 schema 校验，这里再做一次业务范围检查。
     *
     * `search_memos` 是只读工具，不要求 confirmed；结果只返回任务摘要，不回传完整正文。
     */
    fun executeAiTool(
        request: PluginAiToolCallRequest,
        storage: PluginStorage?,
    ): PluginAiToolCallResponse = when (request.tool) {
        AI_TOOL_SEARCH_MEMOS -> searchMemosForAi(request, storage)
        AI_TOOL_ADD_MEMO -> addMemoForAi(request, storage)
        else -> aiToolError(
            PluginAiToolErrorCodes.TOOL_NOT_FOUND,
            "未知 AI 工具：${request.tool}",
        )
    }

    private fun searchMemosForAi(
        request: PluginAiToolCallRequest,
        storage: PluginStorage?,
    ): PluginAiToolCallResponse {
        if (storage == null) {
            return aiToolError(PluginAiToolErrorCodes.DENIED, "插件未获得私有存储授权")
        }
        val query = request.arguments["query"].stringValue()?.trim().orEmpty()
        if (query.isBlank()) {
            return aiToolError(PluginAiToolErrorCodes.INVALID_ARGUMENTS, "query 不能为空")
        }
        if (query.length > AI_QUERY_MAX_LENGTH) {
            return aiToolError(
                PluginAiToolErrorCodes.INVALID_ARGUMENTS,
                "query 最多 $AI_QUERY_MAX_LENGTH 个字",
            )
        }
        val limit = request.arguments["limit"].intValue() ?: AI_LIMIT_DEFAULT
        if (limit !in 1..AI_LIMIT_MAX) {
            return aiToolError(
                PluginAiToolErrorCodes.INVALID_ARGUMENTS,
                "limit 必须在 1..$AI_LIMIT_MAX 之间",
            )
        }

        val matches = storage.readAllRecords(COLLECTION)
            .mapNotNull { record ->
                runCatching { json.decodeFromString<MemoEntry>(record.payload) }.getOrNull()
            }
            .filter { memo ->
                memo.title.contains(query, ignoreCase = true) ||
                    memo.body.contains(query, ignoreCase = true)
            }
            .sortedByDescending { it.updatedAt }
        val items = matches.take(limit)
        val data = buildJsonObject {
            put("total", matches.size)
            put("count", items.size)
            put(
                "items",
                buildJsonArray {
                    items.forEach { memo ->
                        add(
                            buildJsonObject {
                                put("id", memo.id)
                                put("title", memo.title.take(100))
                                if (memo.body.isNotBlank()) {
                                    put("body", memo.body.take(AI_BODY_PREVIEW_LENGTH))
                                }
                                put("priority", memo.priority)
                                put("completed", memo.completedAt != null)
                                memo.deadline?.takeIf { it.isNotBlank() }?.let { put("deadline", it) }
                            },
                        )
                    }
                },
            )
        }
        val summary = if (matches.isEmpty()) {
            "没有找到与「$query」相关的任务"
        } else {
            buildString {
                append("找到 ${matches.size} 条与「$query」相关的任务")
                if (matches.size > items.size) append("，展示前 ${items.size} 条")
            }
        }
        return PluginAiToolCallResponse(
            ok = true,
            result = PluginAiToolResultPayload(
                summary = summary,
                data = data,
                truncated = matches.size > items.size,
            ),
        )
    }

    private fun addMemoForAi(
        request: PluginAiToolCallRequest,
        storage: PluginStorage?,
    ): PluginAiToolCallResponse {
        if (storage == null) {
            return aiToolError(PluginAiToolErrorCodes.DENIED, "插件未获得私有存储授权")
        }
        if (!request.confirmed) {
            return aiToolError(
                PluginAiToolErrorCodes.CONFIRMATION_REQUIRED,
                "写操作需要用户确认",
            )
        }
        readAiToolReceipt(storage, request.requestId)?.let { return it }

        val title = request.arguments["title"].stringValue()?.trim().orEmpty()
        if (title.isBlank()) {
            return aiToolError(PluginAiToolErrorCodes.INVALID_ARGUMENTS, "title 不能为空")
        }
        if (title.length > 100) {
            return aiToolError(PluginAiToolErrorCodes.INVALID_ARGUMENTS, "title 最多 100 个字")
        }
        val body = request.arguments["body"].stringValue().orEmpty()
        if (body.length > MAX_BODY_LENGTH) {
            return aiToolError(
                PluginAiToolErrorCodes.INVALID_ARGUMENTS,
                "body 最多 $MAX_BODY_LENGTH 个字",
            )
        }
        val priority = request.arguments["priority"].intValue() ?: DEFAULT_PRIORITY
        if (priority !in 1..5) {
            return aiToolError(
                PluginAiToolErrorCodes.INVALID_ARGUMENTS,
                "priority 必须在 1..5 之间",
            )
        }
        val deadline = request.arguments["deadline"].stringValue()?.trim().orEmpty()
        if (deadline.isNotBlank()) {
            runCatching { LocalDate.parse(deadline) }.getOrElse {
                return aiToolError(
                    PluginAiToolErrorCodes.INVALID_ARGUMENTS,
                    "deadline 必须为 YYYY-MM-DD 格式",
                )
            }
        }

        val now = System.currentTimeMillis()
        val deadlineDate = deadline.ifBlank { null }?.let { LocalDate.parse(it) }
        val defaultRemindAt = resolveDefaultTaskRemindAt(
            storage = storage,
            deadline = deadlineDate,
            nowMillis = now,
        )
        val memo = MemoEntry(
            id = UUID.randomUUID().toString(),
            title = title,
            body = body,
            priority = priority,
            deadline = deadline.ifBlank { null },
            multiplier = 0,
            completedAt = null,
            createdAt = now,
            updatedAt = now,
            remindAt = defaultRemindAt,
        )
        return try {
            storage.insert(COLLECTION, json.encodeToString(memo), memo.id)
            val response = PluginAiToolCallResponse(
                ok = true,
                result = PluginAiToolResultPayload(
                    summary = "已添加任务「$title」",
                    data = buildJsonObject {
                        put("id", memo.id)
                        put("title", memo.title)
                        put("priority", memo.priority)
                        memo.deadline?.let { put("deadline", it) }
                    },
                ),
                refreshSourceIds = listOf(SOURCE_ENTRIES, SOURCE_SUMMARY),
            )
            writeAiToolReceipt(storage, request.requestId, response)
            response
        } catch (_: Exception) {
            aiToolError(PluginAiToolErrorCodes.INTERNAL_ERROR, "添加任务失败")
        }
    }

    /** 写工具按 requestId 返回 24 小时内的同一结果，避免模型重试造成重复写入。 */
    private fun readAiToolReceipt(
        storage: PluginStorage,
        requestId: String,
    ): PluginAiToolCallResponse? {
        val record = storage.get(AI_RECEIPT_COLLECTION, requestId) ?: return null
        val receipt = runCatching {
            json.decodeFromString<AiToolReceipt>(record.payload)
        }.getOrNull() ?: return null
        if (System.currentTimeMillis() - receipt.createdAt > AI_RECEIPT_TTL_MILLIS) {
            storage.delete(AI_RECEIPT_COLLECTION, requestId)
            return null
        }
        return runCatching {
            json.decodeFromString<PluginAiToolCallResponse>(receipt.responseJson)
        }.getOrNull()
    }

    private fun writeAiToolReceipt(
        storage: PluginStorage,
        requestId: String,
        response: PluginAiToolCallResponse,
    ) {
        val payload = json.encodeToString(
            AiToolReceipt(
                createdAt = System.currentTimeMillis(),
                responseJson = json.encodeToString(response),
            ),
        )
        runCatching {
            if (storage.get(AI_RECEIPT_COLLECTION, requestId) == null) {
                storage.insert(AI_RECEIPT_COLLECTION, payload, requestId)
            } else {
                storage.update(AI_RECEIPT_COLLECTION, requestId, payload)
            }
        }
    }

    @Serializable
    private data class AiToolReceipt(
        val createdAt: Long,
        val responseJson: String,
    )

    private fun aiToolError(code: String, message: String): PluginAiToolCallResponse =
        PluginAiToolCallResponse(
            ok = false,
            error = PluginAiToolErrorPayload(code = code, message = message),
        )

    private fun JsonElement?.stringValue(): String? =
        (this as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun JsonElement?.intValue(): Int? =
        (this as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull

    private fun save(context: PluginActionContext): PluginActionResult {
        val storage = context.storage
            ?: return PluginActionResult.Failure("插件未获得私有存储授权")
        val params = context.request.params
        val saved = persistMemoFromParams(storage, params)
        val error = saved.second
        if (error != null) return PluginActionResult.Failure(error)
        return PluginActionResult.Navigate(PAGE_LIST, listParams(params))
    }

    /**
     * 校验并保存编辑页表单到存储；供 `save` 与 `openSubtasks`（新建/编辑自动保存草稿）共用。
     * 返回 Pair(保存后的任务, 失败原因)。
     */
    private fun persistMemoFromParams(
        storage: PluginStorage,
        params: Map<String, String>,
    ): Pair<MemoEntry?, String?> {
        val title = params["title"]?.trim().orEmpty()
        if (title.isBlank()) return null to "标题不能为空"
        if (title.length > 100) return null to "标题最多 100 个字"
        val body = params["body"].orEmpty()
        if (body.length > MAX_BODY_LENGTH) {
            return null to "正文最多 $MAX_BODY_LENGTH 个字"
        }

        val id = params["id"]?.trim().orEmpty()
        val existing = if (id.isBlank()) null else storage.get(COLLECTION, id)
        if (id.isNotBlank() && existing == null) {
            return null to "任务不存在"
        }
        val previous = existing?.let { record ->
            runCatching { json.decodeFromString<MemoEntry>(record.payload) }.getOrNull()
        }

        val priorityRaw = params["priority"]?.toIntOrNull()
        if (params.containsKey("priority") && priorityRaw == null) {
            return null to "优先级不合法"
        }
        val priority = (priorityRaw ?: previous?.priority ?: DEFAULT_PRIORITY).coerceIn(1, 5)
        val emoji = params["emoji"]
            ?.takeIf { it in MEMO_EMOJIS }
            ?: previous?.emoji
            ?: DEFAULT_EMOJI

        val pinned = params["pinned"]?.toBooleanStrictOrNull() ?: (previous?.pinned ?: false)

        val deadlineRaw = params["deadline"]?.trim().orEmpty()
        val deadline = if (deadlineRaw.isBlank()) {
            null
        } else {
            runCatching { LocalDate.parse(deadlineRaw) }.getOrElse {
                return null to "截止日期格式不正确"
            }
        }

        val repeatRaw = params["repeat"]?.trim()
        val repeat = when {
            repeatRaw.isNullOrEmpty() -> normalizeRepeat(previous?.repeat)
            repeatRaw in REPEAT_RULES -> repeatRaw
            else -> return null to "重复规则不合法"
        }

        val now = System.currentTimeMillis()
        val zone = ZoneId.systemDefault()
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val settings = loadSettings(storage)
        val fallbackTime = LocalTime.of(settings.hour, settings.minute)

        // 提醒解析：优先处理新编辑页的 remindPreset；老页面或测试仅提交 remindDate/remindTime 时完全向后兼容。
        var remindAt = previous?.remindAt
        var remindedAt = previous?.remindedAt
        var presetLabelForPastError: String? = null
        val preset = params["remindPreset"]?.trim()
        if (!preset.isNullOrEmpty()) {
            if (preset !in REMIND_PRESETS) {
                return null to "提醒方式不合法"
            }
            when (preset) {
                REMIND_PRESET_NONE -> {
                    remindAt = null
                    remindedAt = null
                }

                REMIND_PRESET_DEADLINE_DAY, REMIND_PRESET_DEADLINE_BEFORE_1D -> {
                    if (deadline == null) {
                        return null to "请先设置截止日期，或改选其他提醒方式"
                    }
                    val targetDate = if (preset == REMIND_PRESET_DEADLINE_DAY) {
                        deadline
                    } else {
                        deadline.minusDays(1)
                    }
                    val remindTimeRaw = params["remindTime"]?.trim().orEmpty()
                    val remindTime = if (remindTimeRaw.isBlank()) {
                        previousReminderTime(previous?.remindAt) ?: fallbackTime
                    } else {
                        parseTimeOfDay(remindTimeRaw) ?: return null to "提醒时间格式不正确"
                    }
                    val newRemindAt = targetDate.atTime(remindTime)
                        .atZone(zone)
                        .toInstant()
                        .toEpochMilli()
                    remindAt = newRemindAt
                    remindedAt = if (previous?.remindAt == newRemindAt) previous.remindedAt else null
                    val labelPrefix = if (preset == REMIND_PRESET_DEADLINE_DAY) "截止当天" else "提前 1 天"
                    presetLabelForPastError = String.format(
                        Locale.CHINA,
                        "「%s %02d:%02d」",
                        labelPrefix,
                        remindTime.hour,
                        remindTime.minute,
                    )
                }

                REMIND_PRESET_TODAY_EVENING -> {
                    val newRemindAt = today.atTime(EVENING_REMINDER_TIME)
                        .atZone(zone)
                        .toInstant()
                        .toEpochMilli()
                    if (newRemindAt < now - PAST_REMINDER_GRACE_MILLIS) {
                        return null to "今晚 19:00 已过，请改选明早或自定义提醒"
                    }
                    remindAt = newRemindAt
                    remindedAt = if (previous?.remindAt == newRemindAt) previous.remindedAt else null
                }

                REMIND_PRESET_TOMORROW_MORNING -> {
                    val newRemindAt = today.plusDays(1).atTime(DEFAULT_REMINDER_TIME)
                        .atZone(zone)
                        .toInstant()
                        .toEpochMilli()
                    remindAt = newRemindAt
                    remindedAt = if (previous?.remindAt == newRemindAt) previous.remindedAt else null
                }

                REMIND_PRESET_CUSTOM -> {
                    val remindDateRaw = params["remindDate"]?.trim().orEmpty()
                    if (remindDateRaw.isBlank()) {
                        return null to "请选择自定义提醒日期，或改选「不提醒」"
                    }
                    val remindDate = runCatching { LocalDate.parse(remindDateRaw) }.getOrElse {
                        return null to "提醒日期格式不正确"
                    }
                    val remindTimeRaw = params["remindTime"]?.trim().orEmpty()
                    val remindTime = if (remindTimeRaw.isBlank()) {
                        previousReminderTime(previous?.remindAt) ?: DEFAULT_REMINDER_TIME
                    } else {
                        parseTimeOfDay(remindTimeRaw) ?: return null to "提醒时间格式不正确"
                    }
                    val newRemindAt = remindDate.atTime(remindTime)
                        .atZone(zone)
                        .toInstant()
                        .toEpochMilli()
                    remindAt = newRemindAt
                    remindedAt = if (previous?.remindAt == newRemindAt) previous.remindedAt else null
                }
            }
        } else if (params.containsKey("remindDate") || params.containsKey("remindTime")) {
            val remindDateRaw = params["remindDate"]?.trim().orEmpty()
            if (remindDateRaw.isBlank()) {
                remindAt = null
                remindedAt = null
            } else {
                val remindDate = runCatching { LocalDate.parse(remindDateRaw) }.getOrElse {
                    return null to "提醒日期格式不正确"
                }
                val remindTimeRaw = params["remindTime"]?.trim().orEmpty()
                val remindTime = if (remindTimeRaw.isBlank()) {
                    previousReminderTime(previous?.remindAt) ?: DEFAULT_REMINDER_TIME
                } else {
                    parseTimeOfDay(remindTimeRaw) ?: return null to "提醒时间格式不正确"
                }
                val newRemindAt = remindDate.atTime(remindTime)
                    .atZone(zone)
                    .toInstant()
                    .toEpochMilli()
                remindAt = newRemindAt
                remindedAt = if (previous?.remindAt == newRemindAt) previous.remindedAt else null
            }
        }

        // 防呆：用户新设或改动提醒时间时，拦截已过去的时间，避免保存 5 秒后突然弹出过时通知。
        if (remindAt != null &&
            remindAt != previous?.remindAt &&
            remindAt < now - PAST_REMINDER_GRACE_MILLIS
        ) {
            val hint = presetLabelForPastError?.let {
                "${it}已过，请调晚提醒时间或改选其他提醒方式"
            } ?: "提醒时间已过，请选择未来的日期或时间"
            return null to hint
        }

        return try {
            if (id.isBlank()) {
                val memo = MemoEntry(
                    id = UUID.randomUUID().toString(),
                    title = title,
                    body = body,
                    pinned = pinned,
                    priority = priority,
                    emoji = emoji,
                    deadline = deadline?.toString(),
                    multiplier = 0,
                    // 保存过去的截止日期时也保持未完成，让任务进入“已逾期”筛选。
                    completedAt = null,
                    createdAt = now,
                    updatedAt = now,
                    repeat = repeat,
                    subtasks = emptyList(),
                    remindAt = remindAt,
                    remindedAt = remindedAt,
                    spawnedNextId = null,
                )
                storage.insert(COLLECTION, json.encodeToString(memo), memo.id)
                memo to null
            } else {
                val memo = MemoEntry(
                    id = id,
                    title = title,
                    body = body,
                    pinned = pinned,
                    priority = priority,
                    emoji = emoji,
                    deadline = deadline?.toString(),
                    multiplier = if (deadline == null) previous?.multiplier ?: 0 else 0,
                    completedAt = previous?.completedAt,
                    createdAt = previous?.createdAt ?: now,
                    updatedAt = now,
                    repeat = repeat,
                    subtasks = previous?.subtasks ?: emptyList(),
                    remindAt = remindAt,
                    remindedAt = remindedAt,
                    spawnedNextId = previous?.spawnedNextId,
                )
                if (!storage.update(COLLECTION, id, json.encodeToString(memo))) {
                    return null to "任务不存在"
                }
                memo to null
            }
        } catch (error: Exception) {
            null to "保存失败：${error.message ?: "未知错误"}"
        }
    }

    /** 按全局默认策略为新创建的带截止日期任务计算提醒时间；若已过当前时间则返回 null，不阻塞创建。 */
    private fun resolveDefaultTaskRemindAt(
        storage: PluginStorage,
        deadline: LocalDate?,
        nowMillis: Long,
    ): Long? {
        if (deadline == null) return null
        val settings = loadSettings(storage)
        val targetDate = when (settings.defaultTaskRemind) {
            DEFAULT_TASK_REMIND_SAME_DAY -> deadline
            DEFAULT_TASK_REMIND_DAY_BEFORE -> deadline.minusDays(1)
            else -> return null
        }
        val remindTime = LocalTime.of(settings.hour, settings.minute)
        val candidate = targetDate.atTime(remindTime)
            .atZone(ZoneId.systemDefault())
            .toInstant()
            .toEpochMilli()
        return candidate.takeIf { it > nowMillis }
    }

    private fun parseTimeOfDay(raw: String): LocalTime? {
        val parts = raw.split(':')
        if (parts.size != 2) return null
        val hour = parts[0].toIntOrNull() ?: return null
        val minute = parts[1].toIntOrNull() ?: return null
        if (hour !in 0..23 || minute !in 0..59) return null
        return LocalTime.of(hour, minute)
    }

    private fun previousReminderTime(remindAt: Long?): LocalTime? =
        remindAt?.let {
            Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()).toLocalTime()
        }

    private fun quickAdd(context: PluginActionContext): PluginActionResult {
        val storage = context.storage
            ?: return PluginActionResult.Failure("插件未获得私有存储授权")
        val today = LocalDate.now()
        val raw = context.request.params["quick"].orEmpty()
        if (raw.length > MAX_QUICK_LENGTH) {
            return PluginActionResult.Failure("任务内容最多 $MAX_QUICK_LENGTH 个字")
        }
        val parsed = parseQuickAdd(raw, today)
            ?: return PluginActionResult.Failure("请输入任务内容")
        val filter = normalizeFilter(context.request.params["filter"])
        // 没写日期时按当前筛选给默认值：在「今天」「7 天内」视图里新增的任务默认今天截止，其余保持日常任务。
        val deadline = parsed.deadline ?: when (filter) {
            FILTER_TODAY, FILTER_WEEK -> today
            else -> null
        }
        val now = System.currentTimeMillis()
        val zone = ZoneId.systemDefault()
        val remindAt = when {
            parsed.remindTime != null -> {
                val baseDate = deadline ?: today
                var candidate = baseDate.atTime(parsed.remindTime)
                    .atZone(zone)
                    .toInstant()
                    .toEpochMilli()
                if (deadline == null && candidate <= now) {
                    candidate = today.plusDays(1)
                        .atTime(parsed.remindTime)
                        .atZone(zone)
                        .toInstant()
                        .toEpochMilli()
                }
                candidate.takeIf { it > now }
            }

            else -> resolveDefaultTaskRemindAt(storage, deadline, now)
        }
        val memo = MemoEntry(
            id = UUID.randomUUID().toString(),
            title = parsed.title,
            priority = parsed.priority,
            deadline = deadline?.toString(),
            // 逾期任务保留为未完成，交由用户在列表中显式完成或删除。
            completedAt = null,
            createdAt = now,
            updatedAt = now,
            remindAt = remindAt,
        )
        return runCatching {
            storage.insert(COLLECTION, json.encodeToString(memo), memo.id)
            PluginActionResult.Refresh(
                message = quickAddMessage(memo.title, deadline, today, parsed.priority, remindAt),
                undoLabel = "撤销",
                undoAction = PluginAction.Host(ACTION_DISCARD, mapOf("id" to memo.id)),
                clearInputIds = listOf("quick"),
            )
        }.getOrElse { error ->
            PluginActionResult.Failure("添加失败：${error.message ?: "未知错误"}")
        }
    }

    /** 添加成功后的提示：把解析出的截止日期、提醒时间与优先级回显给用户，方便确认理解是否正确。 */
    private fun quickAddMessage(
        title: String,
        deadline: LocalDate?,
        today: LocalDate,
        priority: Int,
        remindAt: Long? = null,
    ): String = buildString {
        append("已添加「")
        append(title)
        append("」")
        append(
            when {
                deadline == null -> " · 日常任务"
                deadline == today -> " · 今天截止"
                deadline == today.plusDays(1) -> " · 明天截止"
                else -> " · ${deadline.format(monthDayFormatter)}截止"
            },
        )
        remindAt?.let {
            append(" · ")
            append(formatFriendlyReminderTime(it, today))
            append("提醒")
        }
        if (priority != DEFAULT_PRIORITY) append(" · 优先级 $priority")
    }

    private fun discard(context: PluginActionContext): PluginActionResult {
        val storage = context.storage
            ?: return PluginActionResult.Failure("插件未获得私有存储授权")
        val id = context.request.params["id"]?.trim().orEmpty()
        if (id.isBlank()) return PluginActionResult.Failure("缺少任务 ID")
        return if (storage.delete(COLLECTION, id)) {
            PluginActionResult.Refresh("已撤销添加")
        } else {
            PluginActionResult.Failure("任务不存在")
        }
    }

    private fun moveToTrash(context: PluginActionContext): PluginActionResult {
        val storage = context.storage
            ?: return PluginActionResult.Failure("插件未获得私有存储授权")
        val id = context.request.params["id"]?.trim().orEmpty()
        if (id.isBlank()) return PluginActionResult.Failure("缺少任务 ID")
        val existing = storage.get(COLLECTION, id)
            ?: return PluginActionResult.Failure("任务不存在")
        val memo = runCatching {
            json.decodeFromString<MemoEntry>(existing.payload)
        }.getOrElse {
            return PluginActionResult.Failure("任务数据损坏")
        }
        val payload = json.encodeToString(TrashEntry(memo = memo, deletedAt = System.currentTimeMillis()))
        return try {
            if (storage.get(TRASH_COLLECTION, id) != null) {
                storage.update(TRASH_COLLECTION, id, payload)
            } else {
                storage.insert(TRASH_COLLECTION, payload, id)
            }
            if (!storage.delete(COLLECTION, id)) {
                storage.delete(TRASH_COLLECTION, id)
                return PluginActionResult.Failure("任务不存在")
            }
            PluginActionResult.Refresh(
                message = "已移入回收站",
                undoLabel = "撤销",
                undoAction = PluginAction.Host(ACTION_RESTORE, mapOf("id" to id)),
            )
        } catch (error: Exception) {
            PluginActionResult.Failure("删除失败：${error.message ?: "未知错误"}")
        }
    }

    private fun togglePin(context: PluginActionContext): PluginActionResult =
        updateMemo(context, "缺少任务 ID") { memo, now ->
            memo.copy(pinned = !memo.pinned, updatedAt = now) to
                (if (memo.pinned) "已取消置顶" else "已置顶")
        }

    private fun complete(context: PluginActionContext): PluginActionResult {
        val storage = context.storage
            ?: return PluginActionResult.Failure("插件未获得私有存储授权")
        val id = context.request.params["id"]?.trim().orEmpty()
        if (id.isBlank()) return PluginActionResult.Failure("缺少任务 ID")
        val existing = storage.get(COLLECTION, id)
            ?: return PluginActionResult.Failure("任务不存在")
        val memo = runCatching {
            json.decodeFromString<MemoEntry>(existing.payload)
        }.getOrElse {
            return PluginActionResult.Failure("任务数据损坏")
        }
        if (memo.completedAt != null) return PluginActionResult.Refresh("任务已完成")
        val now = System.currentTimeMillis()
        val willSpawn = normalizeRepeat(memo.repeat) != REPEAT_NONE && memo.spawnedNextId == null
        return try {
            if (completeTaskRecord(storage, memo, now)) {
                PluginActionResult.Refresh(
                    message = if (willSpawn) "已完成，已生成下一期" else "已完成",
                    undoLabel = "撤销",
                    undoAction = PluginAction.Host(ACTION_REOPEN, mapOf("id" to id)),
                )
            } else {
                PluginActionResult.Failure("任务不存在")
            }
        } catch (error: Exception) {
            PluginActionResult.Failure("完成失败：${error.message ?: "未知错误"}")
        }
    }

    /**
     * 把任务标记为已完成；重复任务在尚未生成下一期时自动生成下一期任务。
     *
     * 原任务保留为已完成记录（带 spawnedNextId），下一期任务重置子任务完成状态；
     * 重复点击完成或撤销后再次完成都不会重复生成，保证幂等。
     */
    private fun completeTaskRecord(
        storage: PluginStorage,
        memo: MemoEntry,
        now: Long,
        today: LocalDate? = null,
    ): Boolean {
        val repeat = normalizeRepeat(memo.repeat)
        var spawnedNextId: String? = null
        if (repeat != REPEAT_NONE && memo.spawnedNextId == null) {
            val next = buildNextOccurrence(memo, repeat, now, today)
            storage.insert(COLLECTION, json.encodeToString(next), next.id)
            spawnedNextId = next.id
        }
        val updated = memo.copy(
            completedAt = now,
            updatedAt = now,
            spawnedNextId = memo.spawnedNextId ?: spawnedNextId,
        )
        val updatedOk = storage.update(COLLECTION, memo.id, json.encodeToString(updated))
        if (!updatedOk && spawnedNextId != null) {
            // 原任务更新失败时回滚刚插入的下一期，避免留下孤儿任务。
            runCatching { storage.delete(COLLECTION, spawnedNextId) }
        }
        return updatedOk
    }

    private fun buildNextOccurrence(
        memo: MemoEntry,
        repeat: String,
        now: Long,
        today: LocalDate?,
    ): MemoEntry {
        val oldDeadline = memo.deadlineDate
        var nextDeadline = oldDeadline?.let { advanceDeadline(it, repeat) }
        val initialNext = nextDeadline
        if (today != null && initialNext != null) {
            var cursor: LocalDate = initialNext
            var guard = 0
            // 逾期自动完成时把下一期顺延到今天或之后，避免下一轮读取再次自动完成。
            while (cursor.isBefore(today) && guard < 1_000) {
                cursor = advanceDeadline(cursor, repeat)
                guard += 1
            }
            nextDeadline = cursor
        }
        val nextRemindAt = memo.remindAt?.let { remindAt ->
            when {
                oldDeadline != null && nextDeadline != null -> {
                    val days = ChronoUnit.DAYS.between(oldDeadline, nextDeadline)
                    shiftReminderByDays(remindAt, days)
                }

                else -> shiftReminderByPeriod(remindAt, repeat)
            }
        }
        return MemoEntry(
            id = UUID.randomUUID().toString(),
            title = memo.title,
            body = memo.body,
            pinned = false,
            priority = memo.priority,
            emoji = memo.emoji,
            deadline = nextDeadline?.toString(),
            multiplier = 0,
            completedAt = null,
            createdAt = now,
            updatedAt = now,
            repeat = repeat,
            subtasks = memo.subtasks.map { it.copy(done = false) },
            remindAt = nextRemindAt,
            remindedAt = null,
            spawnedNextId = null,
        )
    }

    private fun advanceDeadline(date: LocalDate, repeat: String): LocalDate = when (repeat) {
        REPEAT_DAILY -> date.plusDays(1)
        REPEAT_WEEKLY -> date.plusDays(7)
        REPEAT_MONTHLY -> date.plusMonths(1)
        else -> date
    }

    private fun shiftReminderByDays(remindAt: Long, days: Long): Long {
        val zone = ZoneId.systemDefault()
        val shifted = Instant.ofEpochMilli(remindAt).atZone(zone).toLocalDateTime().plusDays(days)
        return shifted.atZone(zone).toInstant().toEpochMilli()
    }

    private fun shiftReminderByPeriod(remindAt: Long, repeat: String): Long {
        val zone = ZoneId.systemDefault()
        val original = Instant.ofEpochMilli(remindAt).atZone(zone).toLocalDateTime()
        val shifted = when (repeat) {
            REPEAT_DAILY -> original.plusDays(1)
            REPEAT_WEEKLY -> original.plusDays(7)
            REPEAT_MONTHLY -> original.plusMonths(1)
            else -> original
        }
        return shifted.atZone(zone).toInstant().toEpochMilli()
    }

    private fun reopen(context: PluginActionContext): PluginActionResult =
        updateMemo(context, "缺少任务 ID") { memo, now ->
            if (memo.completedAt == null) {
                memo to "任务尚未完成"
            } else {
                memo.copy(completedAt = null, updatedAt = now) to "已恢复为待办"
            }
        }

    private fun updateMemo(
        context: PluginActionContext,
        missingMessage: String,
        transform: (MemoEntry, Long) -> Pair<MemoEntry, String>,
    ): PluginActionResult {
        val storage = context.storage
            ?: return PluginActionResult.Failure("插件未获得私有存储授权")
        val id = context.request.params["id"]?.trim().orEmpty()
        if (id.isBlank()) return PluginActionResult.Failure(missingMessage)
        val existing = storage.get(COLLECTION, id)
            ?: return PluginActionResult.Failure("任务不存在")
        val memo = runCatching {
            json.decodeFromString<MemoEntry>(existing.payload)
        }.getOrElse {
            return PluginActionResult.Failure("任务数据损坏")
        }
        val (updated, message) = transform(memo, System.currentTimeMillis())
        return if (storage.update(COLLECTION, id, json.encodeToString(updated))) {
            PluginActionResult.Refresh(message)
        } else {
            PluginActionResult.Failure("任务不存在")
        }
    }

    private fun incrementMultiplier(context: PluginActionContext): PluginActionResult {
        val storage = context.storage
            ?: return PluginActionResult.Failure("插件未获得私有存储授权")
        val id = context.request.params["id"]?.trim().orEmpty()
        if (id.isBlank()) return PluginActionResult.Failure("缺少任务 ID")
        val existing = storage.get(COLLECTION, id)
            ?: return PluginActionResult.Failure("任务不存在")
        val memo = runCatching {
            json.decodeFromString<MemoEntry>(existing.payload)
        }.getOrElse {
            return PluginActionResult.Failure("任务数据损坏")
        }
        if (!memo.isDaily) {
            return PluginActionResult.Failure("只有日常任务可以提升倍率")
        }
        val next = (memo.multiplier + 1).coerceAtMost(99)
        val updated = memo.copy(multiplier = next, updatedAt = System.currentTimeMillis())
        return if (storage.update(COLLECTION, id, json.encodeToString(updated))) {
            PluginActionResult.Refresh("倍率已提升至 ×${next + 1}")
        } else {
            PluginActionResult.Failure("任务不存在")
        }
    }

    private fun restore(context: PluginActionContext): PluginActionResult {
        val storage = context.storage
            ?: return PluginActionResult.Failure("插件未获得私有存储授权")
        val id = context.request.params["id"]?.trim().orEmpty()
        if (id.isBlank()) return PluginActionResult.Failure("缺少任务 ID")
        val record = storage.get(TRASH_COLLECTION, id)
            ?: return PluginActionResult.Failure("回收站中不存在该任务")
        val trash = runCatching {
            json.decodeFromString<TrashEntry>(record.payload)
        }.getOrElse {
            return PluginActionResult.Failure("回收站数据损坏")
        }
        val memo = trash.memo.copy(updatedAt = System.currentTimeMillis())
        return try {
            val payload = json.encodeToString(memo)
            if (storage.get(COLLECTION, id) != null) {
                storage.update(COLLECTION, id, payload)
            } else {
                storage.insert(COLLECTION, payload, id)
            }
            storage.delete(TRASH_COLLECTION, id)
            PluginActionResult.Refresh("已恢复到任务列表")
        } catch (error: Exception) {
            PluginActionResult.Failure("恢复失败：${error.message ?: "未知错误"}")
        }
    }

    private fun deleteForever(context: PluginActionContext): PluginActionResult {
        val storage = context.storage
            ?: return PluginActionResult.Failure("插件未获得私有存储授权")
        val id = context.request.params["id"]?.trim().orEmpty()
        if (id.isBlank()) return PluginActionResult.Failure("缺少任务 ID")
        return if (storage.delete(TRASH_COLLECTION, id)) {
            PluginActionResult.Refresh("已彻底删除")
        } else {
            PluginActionResult.Failure("回收站中不存在该任务")
        }
    }

    private fun emptyTrash(context: PluginActionContext): PluginActionResult {
        val storage = context.storage
            ?: return PluginActionResult.Failure("插件未获得私有存储授权")
        val records = storage.readAllRecords(TRASH_COLLECTION)
        records.forEach { storage.delete(TRASH_COLLECTION, it.id) }
        return PluginActionResult.Refresh("回收站已清空")
    }

    private fun search(context: PluginActionContext): PluginActionResult {
        val query = context.request.params["query"]?.trim().orEmpty()
        if (query.isBlank()) return PluginActionResult.ShowMessage("请输入搜索关键词")
        return PluginActionResult.Navigate(PAGE_SEARCH, mapOf("query" to query))
    }

    private fun setSort(context: PluginActionContext): PluginActionResult =
        PluginActionResult.Navigate(PAGE_LIST, listParams(context.request.params))

    private fun setFilter(context: PluginActionContext): PluginActionResult =
        PluginActionResult.Navigate(PAGE_LIST, listParams(context.request.params))

    private fun loadTasks(context: PluginPageDataContext): PluginDataResult {
        val storage = context.storage
            ?: return PluginDataResult(
                emptyTitle = "无法加载",
                emptyMessage = "插件未获得私有存储授权",
            )
        val now = System.currentTimeMillis()
        val today = LocalDate.now()
        purgeExpiredTrash(storage, now)
        autoCompleteOverdue(storage, today)
        val query = context.request.params["query"]?.trim().orEmpty()
        val sort = normalizeSort(context.request.params["sort"])
        val filter = normalizeFilter(context.request.params["filter"])

        val allTasks = storage.readAllRecords(COLLECTION)
            .mapNotNull { record ->
                runCatching { json.decodeFromString<MemoEntry>(record.payload) }.getOrNull()
            }
        val tasks = allTasks
            .filter { memo -> matchesFilter(memo, filter, today) }
            .filter { memo ->
                query.isBlank() ||
                    memo.title.contains(query, ignoreCase = true) ||
                    memo.body.contains(query, ignoreCase = true)
            }

        val items = orderForDisplay(tasks, sort, today)
            .take(PluginDataLimits.MAX_ITEMS)
            .map { toDataItem(it, sort, today, filter) }
        return PluginDataResult(
            items = items,
            emptyTitle = when {
                query.isNotBlank() -> "没有匹配的任务"
                filter == FILTER_TODAY -> "今天没有任务"
                filter != FILTER_ALL -> "当前筛选下没有任务"
                else -> "暂无任务"
            },
            emptyMessage = when {
                query.isNotBlank() -> "尝试更换关键词，或清空搜索查看全部任务。"
                filter == FILTER_TODAY -> "切换“全部”查看其他任务，或新建一个任务。"
                filter != FILTER_ALL -> "切换到“全部”，或新建一个任务。"
                else -> "新建一个任务，设置截止日期，或作为日常任务持续跟进。"
            },
        )
    }

    /**
     * 展示顺序：已完成沉底；紧急度排序时置顶优先；其余按时间分组（逾期 / 今天 / 本周 / 以后 / 日常），
     * 组内沿用 [sortTasks] 的排序，保证分组标题连续出现、不重复。
     */
    private fun orderForDisplay(
        tasks: List<MemoEntry>,
        sort: String,
        today: LocalDate,
    ): List<MemoEntry> {
        val sorted = sortTasks(tasks, sort, today)
        return sorted.sortedWith(
            compareBy<MemoEntry> { if (it.completedAt != null) 1 else 0 }
                .thenBy { if (sort != SORT_RECENT && it.pinned && it.completedAt == null) 0 else 1 }
                .thenBy { bucketRank(it, today) },
        )
    }

    private fun bucketRank(memo: MemoEntry, today: LocalDate): Int {
        if (memo.completedAt != null) return 5
        val deadline = memo.deadlineDate ?: return 4
        val days = ChronoUnit.DAYS.between(today, deadline)
        return when {
            days < 0 -> 0
            days == 0L -> 1
            days <= 7 -> 2
            else -> 3
        }
    }

    private fun bucketTitle(memo: MemoEntry, sort: String, today: LocalDate): String {
        if (memo.completedAt != null) return "已完成"
        if (sort != SORT_RECENT && memo.pinned) return "置顶"
        return when (bucketRank(memo, today)) {
            0 -> "已逾期"
            1 -> "今天"
            2 -> "本周"
            3 -> "以后"
            else -> "日常"
        }
    }

    private fun searchAll(context: PluginPageDataContext): PluginDataResult {
        val storage = context.storage
            ?: return PluginDataResult(
                emptyTitle = "无法加载",
                emptyMessage = "插件未获得私有存储授权",
                isError = true,
            )
        val query = context.request.params["query"]?.trim().orEmpty()
        if (query.isBlank()) {
            return PluginDataResult(
                emptyTitle = "输入关键词",
                emptyMessage = "搜索任务标题或正文。",
            )
        }
        val limit = (context.request.params["limit"]?.toIntOrNull() ?: 10).coerceIn(1, 20)
        val today = LocalDate.now()
        val items = storage.readAllRecords(COLLECTION)
            .mapNotNull { record ->
                runCatching { json.decodeFromString<MemoEntry>(record.payload) }.getOrNull()
            }
            .filter { memo ->
                memo.title.contains(query, ignoreCase = true) ||
                    memo.body.contains(query, ignoreCase = true)
            }
            .sortedByDescending { it.updatedAt }
            .take(limit)
            .map { memo ->
                val item = toDataItem(memo, SORT_RECENT, today, FILTER_ALL)
                item.copy(
                    subtitle = item.subtitle.replace('\n', ' '),
                    groupTitle = "",
                    titleMaxLines = 1,
                    subtitleMaxLines = 1,
                    footer = "",
                    roomy = false,
                    clickAction = item.actions
                        .firstOrNull { it.action is PluginAction.Navigate }
                        ?.action,
                    swipeRightAction = null,
                    swipeLeftAction = null,
                )
            }
        return PluginDataResult(
            items = items,
            emptyTitle = "没有匹配的任务",
            emptyMessage = "尝试更换关键词。",
        )
    }

    private fun loadSummary(context: PluginPageDataContext): PluginDataResult {
        val storage = context.storage
            ?: return PluginDataResult(
                emptyTitle = "无法加载",
                emptyMessage = "插件未获得私有存储授权",
                isError = true,
            )
        val today = LocalDate.now()
        autoCompleteOverdue(storage, today)
        val tasks = storage.readAllRecords(COLLECTION)
            .mapNotNull { record ->
                runCatching { json.decodeFromString<MemoEntry>(record.payload) }.getOrNull()
            }
        val todayCount = tasks.count { it.completedAt == null && it.deadlineDate == today }
        val dailyCount = tasks.count { it.completedAt == null && it.isDaily }
        val completedCount = tasks.count { it.completedAt != null }
        val openSubtasks = tasks.filter { it.completedAt == null && it.subtasks.isNotEmpty() }
        val subtaskTotal = openSubtasks.sumOf { it.subtaskTotal }
        val subtaskDone = openSubtasks.sumOf { it.subtaskDone }
        val metrics = buildList {
            add(PluginMetric(label = "今日待办", value = todayCount.toString()))
            add(PluginMetric(label = "日常任务", value = dailyCount.toString()))
            add(PluginMetric(label = "已完成", value = completedCount.toString()))
            if (subtaskTotal > 0) {
                add(
                    PluginMetric(
                        label = "子任务完成",
                        value = "$subtaskDone/$subtaskTotal",
                        ratio = subtaskDone.toFloat() / subtaskTotal,
                    ),
                )
            }
        }
        return PluginDataResult(
            metrics = metrics,
            emptyTitle = if (tasks.isEmpty()) "暂无任务" else "",
            emptyMessage = if (tasks.isEmpty()) {
                "新建一个任务，设置截止日期，或作为日常任务持续跟进。"
            } else {
                ""
            },
        )
    }

    private fun loadTrash(context: PluginPageDataContext): PluginDataResult {
        val storage = context.storage
            ?: return PluginDataResult(
                emptyTitle = "无法加载",
                emptyMessage = "插件未获得私有存储授权",
            )
        val now = System.currentTimeMillis()
        purgeExpiredTrash(storage, now)
        val items = storage.readAllRecords(TRASH_COLLECTION)
            .mapNotNull { record ->
                runCatching { json.decodeFromString<TrashEntry>(record.payload) }.getOrNull()
            }
            .sortedByDescending { it.deletedAt }
            .take(PluginDataLimits.MAX_ITEMS)
            .map { trash -> toTrashDataItem(trash, now) }
        return PluginDataResult(
            items = items,
            emptyTitle = "回收站为空",
            emptyMessage = "左滑删除的任务会在这里保留 30 天。",
        )
    }

    private fun purgeExpiredTrash(storage: PluginStorage, now: Long) {
        val cutoff = now - TRASH_RETENTION_MILLIS
        storage.readAllRecords(TRASH_COLLECTION).forEach { record ->
            val entry = runCatching {
                json.decodeFromString<TrashEntry>(record.payload)
            }.getOrNull()
            if (entry == null || entry.deletedAt <= cutoff) {
                storage.delete(TRASH_COLLECTION, record.id)
            }
        }
    }

    internal fun urgencyScore(memo: MemoEntry, today: LocalDate): Double {
        val deadline = memo.deadlineDate
        if (deadline == null) {
            return memo.priority.toDouble() * (memo.multiplier + 1)
        }
        val days = ChronoUnit.DAYS.between(today, deadline).toDouble()
        if (days <= 1.0) return Double.POSITIVE_INFINITY
        return memo.priority.toDouble() / (ln(days) / ln(7.0))
    }

    internal fun sortTasks(
        entries: List<MemoEntry>,
        sort: String,
        today: LocalDate,
    ): List<MemoEntry> {
        val completedLast = compareBy<MemoEntry> { it.completedAt != null }
            .thenByDescending { it.completedAt ?: 0L }
        return when (sort) {
            SORT_RECENT -> entries.sortedWith(
                completedLast
                    .thenBy { it.isDaily }
                    .thenBy { it.deadlineDate ?: LocalDate.MAX }
                    .thenByDescending { urgencyScore(it, today) }
                    .thenByDescending { it.updatedAt },
            )

            else -> entries.sortedWith(
                completedLast
                    .thenByDescending { it.pinned }
                    .thenByDescending { urgencyScore(it, today) }
                    .thenBy { it.deadlineDate ?: LocalDate.MAX }
                    .thenByDescending { it.updatedAt },
            )
        }
    }

    private fun toDataItem(
        memo: MemoEntry,
        sort: String,
        today: LocalDate,
        filter: String,
    ): PluginDataItem {
        val completed = memo.completedAt != null
        val deadline = memo.deadlineDate
        val days = deadline?.let { ChronoUnit.DAYS.between(today, it) }
        val repeat = normalizeRepeat(memo.repeat)
        val metaParts = buildList {
            if (deadline == null) {
                add("日常任务")
                if (!completed && memo.multiplier > 0) add("倍率 ×${memo.multiplier + 1}")
            } else {
                add("截止 ${deadline.format(monthDayFormatter)}")
            }
            if (repeat != REPEAT_NONE) add(repeatMetaLabel(repeat))
            if (!completed) {
                memo.remindAt?.let { remindAt ->
                    if (memo.remindedAt != null) {
                        add("已提醒")
                    } else {
                        add("提醒 ${formatFriendlyReminderTime(remindAt, today)}")
                    }
                }
            }
            if (memo.subtasks.isNotEmpty()) {
                add("子任务 ${memo.subtaskDone}/${memo.subtaskTotal}")
            }
            if (completed) add("已完成")
        }
        val meta = metaParts.joinToString(" · ")
        val preview = memo.body.replace('\n', ' ').trim()
        val subtitle = buildString {
            append(meta)
            if (preview.isNotEmpty()) {
                append('\n')
                append(
                    if (preview.length <= PREVIEW_LENGTH) {
                        preview
                    } else {
                        preview.take(PREVIEW_LENGTH) + "…"
                    },
                )
            }
        }
        // 右侧只放相对时间，一眼扫出「还剩几天」；绝对日期留在副标题里。
        val trailing = when {
            completed -> ""
            deadline == null -> if (memo.multiplier > 0) "×${memo.multiplier + 1}" else ""
            days == null -> ""
            days < 0 -> "逾期 ${-days} 天"
            days == 0L -> "今天"
            days == 1L -> "明天"
            days <= 7 -> "${days} 天后"
            else -> deadline.format(monthDayFormatter)
        }
        // 逾期与今天到期用负色提醒；日常任务用正色与截止任务区分开。
        val tone = when {
            completed -> PluginDataTone.NEUTRAL
            deadline == null -> PluginDataTone.POSITIVE
            days != null && days <= 0 -> PluginDataTone.NEGATIVE
            else -> PluginDataTone.NEUTRAL
        }

        val editParams = buildEditParams(memo, filter, sort)
        val subtaskNavParams = mapOf(
            "id" to memo.id,
            "filter" to filter,
            "sort" to sort,
        )
        // 数据源单条最多 3 个动作：
        // - 有子任务的未完成任务优先给出「子任务」直达入口，避免必须进编辑页滑到底部；
        // - 无子任务的未完成任务保留 编辑 / 完成 / 置顶；编辑页内也可随时切换置顶。
        val actions = buildList {
            add(PluginDataAction("编辑", PluginAction.Navigate(PAGE_EDIT, editParams)))
            if (!completed) {
                if (memo.subtasks.isNotEmpty()) {
                    add(
                        PluginDataAction(
                            label = "子任务 ${memo.subtaskDone}/${memo.subtaskTotal}",
                            action = PluginAction.Navigate(PAGE_SUBTASKS, subtaskNavParams),
                        ),
                    )
                    add(
                        PluginDataAction(
                            label = "完成",
                            action = PluginAction.Host(ACTION_COMPLETE, mapOf("id" to memo.id)),
                        ),
                    )
                } else {
                    add(
                        PluginDataAction(
                            label = "完成",
                            action = PluginAction.Host(ACTION_COMPLETE, mapOf("id" to memo.id)),
                        ),
                    )
                    add(
                        PluginDataAction(
                            label = if (memo.pinned) "取消置顶" else "置顶",
                            action = PluginAction.Host(ACTION_TOGGLE_PIN, mapOf("id" to memo.id)),
                        ),
                    )
                }
            } else {
                add(
                    PluginDataAction(
                        label = if (memo.pinned) "取消置顶" else "置顶",
                        action = PluginAction.Host(ACTION_TOGGLE_PIN, mapOf("id" to memo.id)),
                    ),
                )
                add(
                    PluginDataAction(
                        label = "重新打开",
                        action = PluginAction.Host(ACTION_REOPEN, mapOf("id" to memo.id)),
                    ),
                )
            }
        }

        return PluginDataItem(
            id = memo.id,
            title = memo.title,
            subtitle = subtitle,
            trailing = trailing,
            leadingText = memo.emoji.ifBlank { DEFAULT_EMOJI },
            groupTitle = bucketTitle(memo, sort, today),
            tone = tone,
            completed = completed,
            titleMaxLines = 2,
            subtitleMaxLines = 2,
            footer = if (completed) "" else urgencyLabel(memo, today),
            roomy = true,
            leadingAction = if (!completed && memo.isDaily) {
                PluginDataAction(
                    label = "提升倍率",
                    action = PluginAction.Host(
                        ACTION_INCREMENT_MULTIPLIER,
                        mapOf("id" to memo.id),
                    ),
                )
            } else {
                null
            },
            clickAction = if (completed) null else PluginAction.Navigate(PAGE_EDIT, editParams),
            swipeRightAction = if (!completed) {
                PluginDataAction(
                    label = "完成",
                    action = PluginAction.Host(
                        ACTION_COMPLETE,
                        mapOf("id" to memo.id),
                    ),
                    swipePositionalThreshold = SWIPE_POSITIONAL_THRESHOLD,
                )
            } else {
                null
            },
            swipeLeftAction = PluginDataAction(
                label = "删除",
                action = PluginAction.Host(
                    ACTION_DELETE,
                    mapOf("id" to memo.id),
                ),
                swipePositionalThreshold = SWIPE_POSITIONAL_THRESHOLD,
            ),
            actions = actions,
            actionsInMenu = true,
            badge = if (repeat != REPEAT_NONE) repeatBadgeLabel(repeat) else "",
            progress = memo.subtaskProgress,
            progressLabel = if (memo.subtasks.isEmpty()) {
                ""
            } else {
                "${memo.subtaskDone}/${memo.subtaskTotal}"
            },
        )
    }

    private fun repeatBadgeLabel(repeat: String): String = when (repeat) {
        REPEAT_DAILY -> "每天"
        REPEAT_WEEKLY -> "每周"
        REPEAT_MONTHLY -> "每月"
        else -> ""
    }

    private fun repeatMetaLabel(repeat: String): String = when (repeat) {
        REPEAT_DAILY -> "每天重复"
        REPEAT_WEEKLY -> "每周重复"
        REPEAT_MONTHLY -> "每月重复"
        else -> ""
    }

    private fun buildEditParams(
        memo: MemoEntry,
        filter: String,
        sort: String,
    ): Map<String, String> = buildMap {
        val repeat = normalizeRepeat(memo.repeat)
        put("id", memo.id)
        put("title", memo.title)
        put("body", memo.body)
        put("priority", memo.priority.toString())
        put("emoji", memo.emoji)
        put("pinned", memo.pinned.toString())
        put("filter", filter)
        put("sort", sort)
        memo.deadline?.takeIf { it.isNotBlank() }?.let { put("deadline", it) }
        put("repeat", repeat)
        val remindAt = memo.remindAt
        if (remindAt != null) {
            val local = Instant.ofEpochMilli(remindAt)
                .atZone(ZoneId.systemDefault())
                .toLocalDateTime()
            val deadline = memo.deadlineDate
            val preset = when {
                deadline != null && local.toLocalDate() == deadline -> REMIND_PRESET_DEADLINE_DAY
                deadline != null && local.toLocalDate() == deadline.minusDays(1) ->
                    REMIND_PRESET_DEADLINE_BEFORE_1D
                else -> REMIND_PRESET_CUSTOM
            }
            put("remindPreset", preset)
            put("remindDate", local.toLocalDate().toString())
            put("remindTime", String.format(Locale.CHINA, "%02d:%02d", local.hour, local.minute))
        } else {
            put("remindPreset", REMIND_PRESET_NONE)
        }
    }

    internal fun formatReminderTime(epochMillis: Long): String {
        val local = Instant.ofEpochMilli(epochMillis)
            .atZone(ZoneId.systemDefault())
            .toLocalDateTime()
        return "${local.monthValue}月${local.dayOfMonth}日 " +
            String.format(Locale.CHINA, "%02d:%02d", local.hour, local.minute)
    }

    internal fun formatFriendlyReminderTime(epochMillis: Long, today: LocalDate): String {
        val local = Instant.ofEpochMilli(epochMillis)
            .atZone(ZoneId.systemDefault())
            .toLocalDateTime()
        val time = String.format(Locale.CHINA, "%02d:%02d", local.hour, local.minute)
        val date = local.toLocalDate()
        return when {
            date == today -> "今天 $time"
            date == today.plusDays(1) -> "明天 $time"
            date == today.plusDays(2) -> "后天 $time"
            ChronoUnit.DAYS.between(today, date) in 3..6 ->
                "${weekdayShortLabel(date.dayOfWeek)} $time"
            else -> "${local.monthValue}月${local.dayOfMonth}日 $time"
        }
    }

    private fun weekdayShortLabel(dayOfWeek: DayOfWeek): String = when (dayOfWeek) {
        DayOfWeek.MONDAY -> "周一"
        DayOfWeek.TUESDAY -> "周二"
        DayOfWeek.WEDNESDAY -> "周三"
        DayOfWeek.THURSDAY -> "周四"
        DayOfWeek.FRIDAY -> "周五"
        DayOfWeek.SATURDAY -> "周六"
        DayOfWeek.SUNDAY -> "周日"
    }

    private fun toTrashDataItem(trash: TrashEntry, now: Long): PluginDataItem {
        val memo = trash.memo
        val preview = memo.body.replace('\n', ' ').trim()
        val deletedOn = java.time.Instant.ofEpochMilli(trash.deletedAt)
            .atZone(java.time.ZoneId.systemDefault())
            .toLocalDate()
            .format(trashDateFormatter)
        val remainingDays = (
            (trash.deletedAt + TRASH_RETENTION_MILLIS - now).coerceAtLeast(0) + DAY_MILLIS - 1
            ) / DAY_MILLIS
        val subtitle = buildString {
            append("删除于 $deletedOn · ${remainingDays} 天后清理")
            if (preview.isNotEmpty()) {
                append('\n')
                append(
                    if (preview.length <= PREVIEW_LENGTH) {
                        preview
                    } else {
                        preview.take(PREVIEW_LENGTH) + "…"
                    },
                )
            }
        }

        return PluginDataItem(
            id = memo.id,
            title = memo.title,
            subtitle = subtitle,
            trailing = "",
            leadingText = memo.emoji.ifBlank { DEFAULT_EMOJI },
            titleMaxLines = 2,
            subtitleMaxLines = 2,
            roomy = true,
            actions = listOf(
                PluginDataAction(
                    label = "恢复",
                    action = PluginAction.Host(ACTION_RESTORE, mapOf("id" to memo.id)),
                ),
                PluginDataAction(
                    label = "彻底删除",
                    action = PluginAction.Host(
                        ACTION_DELETE_FOREVER,
                        mapOf("id" to memo.id),
                        confirm = confirmDeleteForever,
                    ),
                ),
            ),
        )
    }

    private fun urgencyLabel(memo: MemoEntry, today: LocalDate): String {
        val score = urgencyScore(memo, today)
        if (score.isInfinite()) return "最高紧急"
        return "紧急 ${formatScore(score)}"
    }

    private fun formatScore(value: Double): String {
        val rounded = (value * 10).roundToInt() / 10.0
        return if (rounded % 1.0 == 0.0) {
            rounded.toInt().toString()
        } else {
            String.format(Locale.US, "%.1f", rounded)
        }
    }

    internal fun parseQuickAdd(raw: String, today: LocalDate): QuickAddResult? {
        var text = raw.trim()
        if (text.isBlank()) return null

        var priority = DEFAULT_PRIORITY
        Regex("""(?i)(?:^|\s)p([1-5])(?=\s|$)""").find(text)?.let { match ->
            priority = match.groupValues[1].toInt()
            text = text.removeRange(match.range).trim()
        }

        // 时间既保留在标题中以便阅读，也解析出 LocalTime 供快速添加自动设置单次提醒。
        val timeRegex = Regex("""\b\d{1,2}:\d{2}\b|\d{1,2}[点时](\d{1,2}分?)?""")
        val timeTokens = timeRegex.findAll(text).map { it.value }.toList()
        val remindTime = timeTokens.firstNotNullOfOrNull { parseQuickTimeToken(it) }
        text = text.replace(timeRegex, " ").replace(Regex("\\s+"), " ").trim()

        var deadline: LocalDate? = null
        var forcedDaily = false
        Regex("^(?:日常|每天|每日)(?=\\s|$)").find(text)?.let { match ->
            forcedDaily = true
            text = text.removeRange(match.range).trim()
        }

        Regex("^(今天|今日|明天|明日|后天|大后天)").find(text)?.let { match ->
            deadline = when (match.value) {
                "今天", "今日" -> today
                "明天", "明日" -> today.plusDays(1)
                "后天" -> today.plusDays(2)
                else -> today.plusDays(3)
            }
            text = text.removeRange(match.range).trim()
        }

        if (deadline == null) {
            Regex("""^(\d{1,3})\s*天后""").find(text)?.let { match ->
                deadline = today.plusDays(match.groupValues[1].toLong())
                text = text.removeRange(match.range).trim()
            }
        }

        if (deadline == null) {
            Regex("^(?:本)?周末").find(text)?.let { match ->
                deadline = today.with(TemporalAdjusters.nextOrSame(DayOfWeek.SATURDAY))
                text = text.removeRange(match.range).trim()
            }
        }

        if (deadline == null) {
            Regex("^(?:本)?(?:月底|月末)").find(text)?.let { match ->
                deadline = today.with(TemporalAdjusters.lastDayOfMonth())
                text = text.removeRange(match.range).trim()
            }
        }

        if (deadline == null) {
            Regex("^下(?:周|星期|礼拜)([一二三四五六日天])").find(text)?.let { match ->
                val day = parseDayOfWeek(match.groupValues[1]) ?: return@let
                deadline = today.with(TemporalAdjusters.next(DayOfWeek.MONDAY))
                    .plusDays(day.value - 1L)
                text = text.removeRange(match.range).trim()
            }
        }

        if (deadline == null) {
            Regex("^(?:周|星期|礼拜)([一二三四五六日天])").find(text)?.let { match ->
                val day = parseDayOfWeek(match.groupValues[1]) ?: return@let
                deadline = today.with(TemporalAdjusters.nextOrSame(day))
                text = text.removeRange(match.range).trim()
            }
        }

        if (deadline == null) {
            Regex("""^(\d{4})-(\d{1,2})-(\d{1,2})""").find(text)?.let { match ->
                val parsed = runCatching {
                    LocalDate.of(
                        match.groupValues[1].toInt(),
                        match.groupValues[2].toInt(),
                        match.groupValues[3].toInt(),
                    )
                }.getOrNull()
                if (parsed != null) {
                    deadline = parsed
                    text = text.removeRange(match.range).trim()
                }
            }
        }

        if (deadline == null) {
            Regex("""^(\d{1,2})月(\d{1,2})[日号]?""").find(text)?.let { match ->
                val parsed = resolveMonthDay(
                    today,
                    match.groupValues[1].toInt(),
                    match.groupValues[2].toInt(),
                )
                if (parsed != null) {
                    deadline = parsed
                    text = text.removeRange(match.range).trim()
                }
            }
        }

        if (deadline == null) {
            Regex("""^(\d{1,2})-(\d{1,2})(?=\s|$)""").find(text)?.let { match ->
                val parsed = resolveMonthDay(
                    today,
                    match.groupValues[1].toInt(),
                    match.groupValues[2].toInt(),
                )
                if (parsed != null) {
                    deadline = parsed
                    text = text.removeRange(match.range).trim()
                }
            }
        }

        val cleaned = text.replace(Regex("\\s+"), " ").trim()
        val title = buildString {
            append(cleaned)
            if (timeTokens.isNotEmpty()) {
                if (isNotEmpty()) append(' ')
                append(timeTokens.joinToString(" "))
            }
        }.take(100)
        if (title.isBlank()) return null
        // 显式写了「日常」时忽略解析出的日期，保持为日常任务。
        return QuickAddResult(
            title = title,
            deadline = if (forcedDaily) null else deadline,
            priority = priority,
            remindTime = remindTime,
        )
    }

    private fun parseQuickTimeToken(token: String): LocalTime? {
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

    private fun parseDayOfWeek(value: String): DayOfWeek? = when (value) {
        "一" -> DayOfWeek.MONDAY
        "二" -> DayOfWeek.TUESDAY
        "三" -> DayOfWeek.WEDNESDAY
        "四" -> DayOfWeek.THURSDAY
        "五" -> DayOfWeek.FRIDAY
        "六" -> DayOfWeek.SATURDAY
        "日", "天" -> DayOfWeek.SUNDAY
        else -> null
    }

    private fun resolveMonthDay(today: LocalDate, month: Int, day: Int): LocalDate? =
        runCatching {
            val candidate = LocalDate.of(today.year, month, day)
            if (candidate.isBefore(today)) candidate.plusYears(1) else candidate
        }.getOrNull()

    private fun normalizeSort(value: String?): String =
        if (value == SORT_RECENT) SORT_RECENT else SORT_URGENCY

    private fun normalizeFilter(value: String?): String = when (value) {
        FILTER_ALL, FILTER_TODAY, FILTER_WEEK, FILTER_OVERDUE, FILTER_DAILY -> value
        else -> FILTER_ALL
    }

    private fun matchesFilter(memo: MemoEntry, filter: String, today: LocalDate): Boolean {
        val deadline = memo.deadlineDate
        return when (filter) {
            FILTER_TODAY -> deadline == today || memo.isDaily
            FILTER_WEEK -> deadline != null &&
                !deadline.isBefore(today) &&
                ChronoUnit.DAYS.between(today, deadline) <= 7
            FILTER_OVERDUE -> deadline != null && deadline.isBefore(today)
            FILTER_DAILY -> memo.isDaily
            else -> true
        }
    }

    private fun listParams(params: Map<String, String>): Map<String, String> = buildMap {
        put("sort", normalizeSort(params["sort"]))
        put("filter", normalizeFilter(params["filter"]))
        params["query"]?.trim()?.takeIf { it.isNotBlank() }?.let { put("query", it) }
    }

    // ---------- 每日提醒 ----------

    internal fun loadSettings(storage: PluginStorage): MemoSettings {
        val record = storage.get(SETTINGS_COLLECTION, SETTINGS_RECORD_ID) ?: return MemoSettings()
        return runCatching { json.decodeFromString<MemoSettings>(record.payload) }
            .getOrDefault(MemoSettings())
    }

    private fun saveSettings(storage: PluginStorage, settings: MemoSettings) {
        val payload = json.encodeToString(settings)
        if (storage.get(SETTINGS_COLLECTION, SETTINGS_RECORD_ID) == null) {
            storage.insert(SETTINGS_COLLECTION, payload, SETTINGS_RECORD_ID)
        } else {
            storage.update(SETTINGS_COLLECTION, SETTINGS_RECORD_ID, payload)
        }
    }

    /** 设置页的当前值：摘要展示真正有用的提醒状态，控件由 fieldValues 回填后各自触发动作即时保存。 */
    private fun loadSettingsSummary(context: PluginPageDataContext): PluginDataResult {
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

    private fun normalizeReminderDays(value: String?): String =
        value?.takeIf { it in REMINDER_DAYS_OPTIONS } ?: REMINDER_DAYS_EVERYDAY

    private fun normalizeDefaultTaskRemind(value: String?): String =
        value?.takeIf { it in DEFAULT_TASK_REMIND_OPTIONS } ?: DEFAULT_TASK_REMIND_NONE

    private fun reminderModeLabel(mode: String): String = when (mode) {
        REMINDER_MODE_URGENT_ONLY -> "最高紧急"
        REMINDER_MODE_TOP_N -> "排行前 N"
        else -> "紧急 + 其余前 N"
    }

    private fun reminderDaysLabel(days: String): String = when (days) {
        REMINDER_DAYS_WEEKDAYS -> "仅工作日"
        REMINDER_DAYS_WEEKENDS -> "仅周末"
        else -> "每天"
    }

    private fun defaultTaskRemindLabel(mode: String): String = when (mode) {
        DEFAULT_TASK_REMIND_SAME_DAY -> "截止当天提醒"
        DEFAULT_TASK_REMIND_DAY_BEFORE -> "提前 1 天提醒"
        else -> "不自动提醒"
    }

    private fun matchesReminderDay(date: LocalDate, scheduleDays: String): Boolean =
        when (normalizeReminderDays(scheduleDays)) {
            REMINDER_DAYS_WEEKDAYS -> date.dayOfWeek != DayOfWeek.SATURDAY &&
                date.dayOfWeek != DayOfWeek.SUNDAY
            REMINDER_DAYS_WEEKENDS -> date.dayOfWeek == DayOfWeek.SATURDAY ||
                date.dayOfWeek == DayOfWeek.SUNDAY
            else -> true
        }

    private fun updateSettings(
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

    private fun setReminderEnabled(context: PluginActionContext): PluginActionResult {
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

    private fun setReminderTime(context: PluginActionContext): PluginActionResult {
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

    private fun setReminderTimePreset(context: PluginActionContext): PluginActionResult {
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

    private fun setReminderDays(context: PluginActionContext): PluginActionResult {
        val days = context.request.params["remindDays"]?.takeIf { it in REMINDER_DAYS_OPTIONS }
            ?: return PluginActionResult.Failure("提醒频率不合法")
        return updateSettings(
            context,
            transform = { it.copy(scheduleDays = days, lastDailyFiredDate = null) },
            message = { "每日提醒频率已设为「${reminderDaysLabel(days)}」" },
        )
    }

    private fun setReminderMode(context: PluginActionContext): PluginActionResult {
        val mode = context.request.params["remindMode"]?.takeIf { it in REMINDER_MODES }
            ?: return PluginActionResult.Failure("提醒内容不合法")
        return updateSettings(
            context,
            transform = { it.copy(mode = mode) },
            message = { "提醒内容已更新为「${reminderModeLabel(mode)}」" },
        )
    }

    private fun setReminderTopN(context: PluginActionContext): PluginActionResult {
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

    private fun setDefaultTaskRemind(context: PluginActionContext): PluginActionResult {
        val mode = context.request.params["defaultTaskRemind"]
            ?.takeIf { it in DEFAULT_TASK_REMIND_OPTIONS }
            ?: return PluginActionResult.Failure("默认提醒选项不合法")
        return updateSettings(
            context,
            transform = { it.copy(defaultTaskRemind = mode) },
            message = { "新建截止任务默认策略已设为「${defaultTaskRemindLabel(mode)}」" },
        )
    }

    private fun previewReminder(context: PluginActionContext): PluginActionResult {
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

    private fun setAutoCompleteOverdue(context: PluginActionContext): PluginActionResult {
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
    private fun autoCompleteOverdue(storage: PluginStorage, today: LocalDate): Int {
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

    /** 下次触发时间：综合提醒频率（每天/工作日/周末）与今日是否已触发，跳过不生效日期。 */
    internal fun nextReminderRunAt(settings: MemoSettings, now: LocalDateTime): Long? {
        if (!settings.enabled) return null
        val today = now.toLocalDate()
        val todayTarget = today.atTime(settings.hour, settings.minute)
        var candidateDate = if (settings.lastDailyFiredDate == today.toString() ||
            !todayTarget.isAfter(now)
        ) {
            today.plusDays(1)
        } else {
            today
        }
        repeat(7) {
            if (matchesReminderDay(candidateDate, settings.scheduleDays)) {
                return candidateDate.atTime(settings.hour, settings.minute)
                    .atZone(ZoneId.systemDefault())
                    .toInstant()
                    .toEpochMilli()
            }
            candidateDate = candidateDate.plusDays(1)
        }
        return null
    }

    private fun reminderLine(memo: MemoEntry, today: LocalDate): String {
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

    /** 按提醒模式挑选任务并生成通知内容；没有符合条件的任务时返回 null（本次不通知）。 */
    internal fun buildReminderNotification(
        settings: MemoSettings,
        tasks: List<MemoEntry>,
        today: LocalDate,
    ): PluginScheduledNotification? {
        if (!settings.enabled) return null
        val ordered = sortTasks(tasks.filter { it.completedAt == null }, SORT_URGENCY, today)
        if (ordered.isEmpty()) return null
        val topN = settings.topN.coerceIn(1, REMINDER_MAX_TOP_N)
        val urgent = ordered.filter { urgencyScore(it, today).isInfinite() }
        val others = ordered.filterNot { urgencyScore(it, today).isInfinite() }
        val selected = when (settings.mode) {
            REMINDER_MODE_URGENT_ONLY -> urgent
            REMINDER_MODE_TOP_N -> ordered.take(topN)
            // 紧急 + 前 N：全部最高紧急，再补上「除紧急以外」紧急指数最高的 N 个。
            else -> urgent + others.take(topN)
        }
        if (selected.isEmpty()) return null
        val shown = selected.take(REMINDER_MAX_ITEMS)
        val title = when {
            settings.mode == REMINDER_MODE_URGENT_ONLY -> "最高紧急任务 · ${selected.size} 项"
            settings.mode == REMINDER_MODE_TOP_N -> "任务提醒 · 前 ${shown.size} 项"
            urgent.isEmpty() -> "任务提醒 · ${shown.size} 项"
            else -> "最高紧急 ${urgent.size} 项 · 其余 ${(shown.size - urgent.size).coerceAtLeast(0)} 项"
        }
        val body = shown.joinToString("\n") { reminderLine(it, today) }
        return PluginScheduledNotification(
            title = title.take(PluginHostProtocol.MAX_TITLE_LENGTH),
            body = body.take(PluginHostProtocol.MAX_BODY_LENGTH),
        )
    }

    // ---------- 任务级单次提醒（与每日提醒共用宿主 notification.schedule） ----------

    private fun readAllMemos(storage: PluginStorage): List<MemoEntry> =
        storage.readAllRecords(COLLECTION).mapNotNull { record ->
            runCatching { json.decodeFromString<MemoEntry>(record.payload) }.getOrNull()
        }

    /** 尚未触发的任务级提醒中最早的时间；已过期但未触发的返回 nowMillis 以尽快触发。 */
    private fun nextTaskReminderAt(storage: PluginStorage, nowMillis: Long): Long? {
        val earliest = readAllMemos(storage)
            .filter { it.completedAt == null && it.remindAt != null && it.remindedAt == null }
            .mapNotNull { it.remindAt }
            .minOrNull()
            ?: return null
        return maxOf(earliest, nowMillis)
    }

    private fun isDailyReminderDue(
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

    private fun markDueTaskReminders(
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

    private fun buildTaskReminderNotification(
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

    private fun combineNotifications(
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

    /** 宿主查询定时任务：取每日提醒与任务级单次提醒中最早的下次触发时间。 */
    fun querySchedule(
        storage: PluginStorage?,
        nowMillis: Long = System.currentTimeMillis(),
    ): PluginSchedule {
        val settings = storage?.let { loadSettings(it) } ?: MemoSettings()
        val now = Instant.ofEpochMilli(nowMillis)
            .atZone(ZoneId.systemDefault())
            .toLocalDateTime()
        val dailyNext = nextReminderRunAt(settings, now)
        val taskNext = storage?.let { nextTaskReminderAt(it, nowMillis) }
        val next = listOfNotNull(dailyNext, taskNext).minOrNull()
        return PluginSchedule(enabled = next != null, nextRunAt = next ?: 0L)
    }

    /** 宿主到点回调：发送到期的任务级单次提醒与每日提醒，并给出下次触发时间。 */
    fun runScheduledTask(storage: PluginStorage?, firedAt: Long): PluginScheduledTaskResult {
        val settings = storage?.let { loadSettings(it) } ?: MemoSettings()
        val now = Instant.ofEpochMilli(firedAt)
            .atZone(ZoneId.systemDefault())
            .toLocalDateTime()
        val today = now.toLocalDate()
        val tasks = storage?.let { readAllMemos(it) }.orEmpty()
        val dueReminders = storage?.let { markDueTaskReminders(it, tasks, firedAt) }.orEmpty()
        val taskNotification = buildTaskReminderNotification(dueReminders, today)

        var updatedSettings = settings
        var dailyNotification: PluginScheduledNotification? = null
        if (isDailyReminderDue(settings, now, firedAt)) {
            dailyNotification = buildReminderNotification(settings, tasks, today)
            updatedSettings = settings.copy(lastDailyFiredDate = today.toString())
            storage?.let { saveSettings(it, updatedSettings) }
        }
        val notification = combineNotifications(taskNotification, dailyNotification)
        val dailyNext = nextReminderRunAt(updatedSettings, now)
        val taskNext = storage?.let { nextTaskReminderAt(it, firedAt) }
        val next = listOfNotNull(dailyNext, taskNext).minOrNull() ?: 0L
        return PluginScheduledTaskResult(notification = notification, nextRunAt = next)
    }

    // ---------- 子任务 ----------

    private fun subtaskBaseParams(
        taskId: String,
        params: Map<String, String>,
    ): Map<String, String> = buildMap {
        put("id", taskId)
        params["filter"]?.takeIf { it.isNotBlank() }?.let { put("filter", normalizeFilter(it)) }
        params["sort"]?.takeIf { it.isNotBlank() }?.let { put("sort", normalizeSort(it)) }
    }

    private fun loadSubtasks(context: PluginPageDataContext): PluginDataResult {
        val storage = context.storage
            ?: return PluginDataResult(
                emptyTitle = "无法加载",
                emptyMessage = "插件未获得私有存储授权",
                isError = true,
            )
        val taskId = context.request.params["id"]?.trim().orEmpty()
        if (taskId.isBlank()) {
            return PluginDataResult(
                emptyTitle = "未选择任务",
                emptyMessage = "请从任务列表或编辑页进入子任务管理。",
            )
        }
        val record = storage.get(COLLECTION, taskId)
            ?: return PluginDataResult(
                emptyTitle = "任务不存在",
                emptyMessage = "该任务可能已被删除。",
            )
        val memo = runCatching { json.decodeFromString<MemoEntry>(record.payload) }.getOrNull()
            ?: return PluginDataResult(
                emptyTitle = "任务数据损坏",
                emptyMessage = "无法读取该任务的子任务。",
                isError = true,
            )
        val baseParams = subtaskBaseParams(taskId, context.request.params)
        val requestedEditId = context.request.params["subtaskId"]?.trim().orEmpty()
        val editingSubtask = memo.subtasks.firstOrNull { it.id == requestedEditId }

        val pending = memo.subtasks.filterNot { it.done }
        val completed = memo.subtasks.filter { it.done }
        val items = buildList {
            pending.forEachIndexed { index, subtask ->
                add(
                    toSubtaskDataItem(
                        baseParams = baseParams,
                        subtask = subtask,
                        groupTitle = "待完成（${pending.size}）",
                        indexInGroup = index,
                        groupSize = pending.size,
                        isEditing = editingSubtask?.id == subtask.id,
                    ),
                )
            }
            completed.forEachIndexed { index, subtask ->
                add(
                    toSubtaskDataItem(
                        baseParams = baseParams,
                        subtask = subtask,
                        groupTitle = "已完成（${completed.size}）",
                        indexInGroup = index,
                        groupSize = completed.size,
                        isEditing = editingSubtask?.id == subtask.id,
                    ),
                )
            }
        }

        val allDone = memo.subtasks.isNotEmpty() && memo.subtaskDone == memo.subtaskTotal
        val metrics = if (editingSubtask != null) {
            listOf(
                PluginMetric(
                    label = "正在重命名",
                    value = editingSubtask.title.take(20),
                    tone = PluginDataTone.POSITIVE,
                ),
                PluginMetric(
                    label = "子任务完成",
                    value = "${memo.subtaskDone}/${memo.subtaskTotal}",
                    ratio = memo.subtaskProgress,
                ),
            )
        } else {
            listOf(
                PluginMetric(label = "任务", value = memo.title.take(28)),
                PluginMetric(
                    label = "子任务完成",
                    value = "${memo.subtaskDone}/${memo.subtaskTotal}",
                    ratio = memo.subtaskProgress,
                    tone = if (allDone) PluginDataTone.POSITIVE else PluginDataTone.NEUTRAL,
                ),
                PluginMetric(
                    label = "主任务",
                    value = if (memo.completedAt != null) "已完成" else "进行中",
                    tone = if (memo.completedAt != null) {
                        PluginDataTone.POSITIVE
                    } else {
                        PluginDataTone.NEUTRAL
                    },
                ),
            )
        }

        val primaryAction = when {
            editingSubtask != null -> PluginDataAction(
                label = "取消重命名",
                action = PluginAction.Navigate(PAGE_SUBTASKS, baseParams),
                emphasis = com.lifehub.pluginapi.PluginButtonEmphasis.SECONDARY,
            )

            allDone && memo.completedAt == null -> PluginDataAction(
                label = "子任务已全完成 · 标记主任务完成",
                action = PluginAction.Host(ACTION_COMPLETE, mapOf("id" to taskId)),
                emphasis = com.lifehub.pluginapi.PluginButtonEmphasis.PRIMARY,
            )

            memo.completedAt != null -> PluginDataAction(
                label = "重新打开主任务",
                action = PluginAction.Host(ACTION_REOPEN, mapOf("id" to taskId)),
                emphasis = com.lifehub.pluginapi.PluginButtonEmphasis.SECONDARY,
            )

            else -> null
        }

        return PluginDataResult(
            items = items,
            metrics = metrics,
            primaryAction = primaryAction,
            emptyTitle = "暂无子任务",
            emptyMessage = "在上方输入步骤按键盘完成键即可连续添加；用分号「；」隔开可一次添加多条。",
        )
    }

    private fun toSubtaskDataItem(
        baseParams: Map<String, String>,
        subtask: Subtask,
        groupTitle: String,
        indexInGroup: Int,
        groupSize: Int,
        isEditing: Boolean,
    ): PluginDataItem {
        val taskId = baseParams.getValue("id")
        val itemActionParams = mapOf("id" to taskId, "subtaskId" to subtask.id)
        val firstAction = when {
            indexInGroup > 0 -> PluginDataAction(
                label = "上移",
                action = PluginAction.Host(
                    ACTION_MOVE_SUBTASK,
                    itemActionParams + ("direction" to "up"),
                ),
            )

            indexInGroup < groupSize - 1 -> PluginDataAction(
                label = "下移",
                action = PluginAction.Host(
                    ACTION_MOVE_SUBTASK,
                    itemActionParams + ("direction" to "down"),
                ),
            )

            else -> PluginDataAction(
                label = if (subtask.done) "取消完成" else "完成",
                action = PluginAction.Host(ACTION_TOGGLE_SUBTASK, itemActionParams),
            )
        }
        return PluginDataItem(
            id = subtask.id,
            title = subtask.title,
            subtitle = when {
                isEditing -> "正在重命名…"
                subtask.done -> "已完成"
                else -> "待完成"
            },
            trailing = if (isEditing) "编辑中" else "",
            leadingText = if (subtask.done) "☑" else "☐",
            groupTitle = groupTitle,
            tone = if (subtask.done || isEditing) {
                PluginDataTone.POSITIVE
            } else {
                PluginDataTone.NEUTRAL
            },
            completed = subtask.done,
            titleMaxLines = 2,
            subtitleMaxLines = 1,
            roomy = true,
            clickAction = PluginAction.Host(ACTION_TOGGLE_SUBTASK, itemActionParams),
            swipeRightAction = PluginDataAction(
                label = if (subtask.done) "取消完成" else "完成",
                action = PluginAction.Host(ACTION_TOGGLE_SUBTASK, itemActionParams),
                swipePositionalThreshold = SWIPE_POSITIONAL_THRESHOLD,
            ),
            swipeLeftAction = PluginDataAction(
                label = "删除",
                action = PluginAction.Host(ACTION_DELETE_SUBTASK, itemActionParams),
                swipePositionalThreshold = SWIPE_POSITIONAL_THRESHOLD,
            ),
            actions = listOf(
                firstAction,
                PluginDataAction(
                    label = "重命名",
                    action = PluginAction.Navigate(
                        PAGE_SUBTASKS,
                        baseParams + mapOf(
                            "subtaskId" to subtask.id,
                            "subtaskTitle" to subtask.title,
                        ),
                    ),
                ),
                PluginDataAction(
                    label = "删除",
                    action = PluginAction.Host(ACTION_DELETE_SUBTASK, itemActionParams),
                ),
            ),
            actionsInMenu = true,
        )
    }

    /**
     * 从编辑页进入子任务管理：
     * - 新建任务只要填了标题就会自动先保存再直达子任务，不再逼用户退回列表重新找任务；
     * - 编辑已有任务时若带有表单内容，也先自动保存修改再进入，避免草稿丢失。
     */
    private fun openSubtasks(context: PluginActionContext): PluginActionResult {
        val storage = context.storage
            ?: return PluginActionResult.Failure("插件未获得私有存储授权")
        val params = context.request.params
        val taskId = params["id"]?.trim().orEmpty()
        val hasTitleParam = !params["title"]?.trim().isNullOrEmpty()

        if (taskId.isBlank()) {
            if (!hasTitleParam) {
                return PluginActionResult.Failure("请先填写任务标题，再管理子任务")
            }
            val (created, error) = persistMemoFromParams(storage, params)
            if (error != null || created == null) {
                return PluginActionResult.Failure(error ?: "保存任务失败")
            }
            return PluginActionResult.Navigate(
                PAGE_SUBTASKS,
                subtaskBaseParams(created.id, params),
            )
        }

        if (storage.get(COLLECTION, taskId) == null) {
            return PluginActionResult.Failure("任务不存在")
        }
        if (hasTitleParam) {
            val (_, error) = persistMemoFromParams(storage, params)
            if (error != null) return PluginActionResult.Failure(error)
        }
        return PluginActionResult.Navigate(PAGE_SUBTASKS, subtaskBaseParams(taskId, params))
    }

    private fun openEditFromSubtasks(context: PluginActionContext): PluginActionResult {
        val storage = context.storage
            ?: return PluginActionResult.Failure("插件未获得私有存储授权")
        val taskId = context.request.params["id"]?.trim().orEmpty()
        if (taskId.isBlank()) return PluginActionResult.Failure("缺少任务 ID")
        val record = storage.get(COLLECTION, taskId)
            ?: return PluginActionResult.Failure("任务不存在")
        val memo = runCatching { json.decodeFromString<MemoEntry>(record.payload) }.getOrElse {
            return PluginActionResult.Failure("任务数据损坏")
        }
        val filter = normalizeFilter(context.request.params["filter"])
        val sort = normalizeSort(context.request.params["sort"])
        return PluginActionResult.Navigate(PAGE_EDIT, buildEditParams(memo, filter, sort))
    }

    private fun saveSubtask(context: PluginActionContext): PluginActionResult {
        val storage = context.storage
            ?: return PluginActionResult.Failure("插件未获得私有存储授权")
        val params = context.request.params
        val taskId = params["id"]?.trim().orEmpty()
        if (taskId.isBlank()) return PluginActionResult.Failure("请先保存任务，再添加子任务")
        val rawTitle = params["subtaskTitle"]?.trim().orEmpty()
        if (rawTitle.isBlank()) return PluginActionResult.Failure("请输入子任务内容")
        val record = storage.get(COLLECTION, taskId)
            ?: return PluginActionResult.Failure("任务不存在")
        val memo = runCatching { json.decodeFromString<MemoEntry>(record.payload) }.getOrElse {
            return PluginActionResult.Failure("任务数据损坏")
        }
        val subtaskId = params["subtaskId"]?.trim().orEmpty()
        val now = System.currentTimeMillis()
        return if (subtaskId.isNotBlank()) {
            if (rawTitle.length > SUBTASK_TITLE_MAX_LENGTH) {
                return PluginActionResult.Failure("子任务内容最多 $SUBTASK_TITLE_MAX_LENGTH 个字")
            }
            if (memo.subtasks.none { it.id == subtaskId }) {
                return PluginActionResult.Failure("子任务不存在")
            }
            val updated = memo.copy(
                subtasks = memo.subtasks.map {
                    if (it.id == subtaskId) it.copy(title = rawTitle) else it
                },
                updatedAt = now,
            )
            if (storage.update(COLLECTION, taskId, json.encodeToString(updated))) {
                // 重命名后返回只带任务上下文的页面参数，退出重命名状态。
                PluginActionResult.Navigate(PAGE_SUBTASKS, subtaskBaseParams(taskId, params))
            } else {
                PluginActionResult.Failure("任务不存在")
            }
        } else {
            val titles = rawTitle
                .split('\n', '；', ';')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            if (titles.isEmpty()) return PluginActionResult.Failure("请输入子任务内容")
            if (titles.any { it.length > SUBTASK_TITLE_MAX_LENGTH }) {
                return PluginActionResult.Failure("单条子任务最多 $SUBTASK_TITLE_MAX_LENGTH 个字")
            }
            if (memo.subtasks.size + titles.size > SUBTASK_MAX_COUNT) {
                return PluginActionResult.Failure("子任务最多 $SUBTASK_MAX_COUNT 个")
            }
            val added = titles.map { text ->
                Subtask(
                    id = UUID.randomUUID().toString(),
                    title = text,
                    done = false,
                )
            }
            val updated = memo.copy(subtasks = memo.subtasks + added, updatedAt = now)
            if (storage.update(COLLECTION, taskId, json.encodeToString(updated))) {
                val msg = if (added.size == 1) {
                    "已添加子任务"
                } else {
                    "已批量添加 ${added.size} 条子任务"
                }
                PluginActionResult.Refresh(
                    message = msg,
                    clearInputIds = listOf("subtaskTitle"),
                )
            } else {
                PluginActionResult.Failure("任务不存在")
            }
        }
    }

    private fun toggleSubtask(context: PluginActionContext): PluginActionResult {
        val storage = context.storage
            ?: return PluginActionResult.Failure("插件未获得私有存储授权")
        val taskId = context.request.params["id"]?.trim().orEmpty()
        val subtaskId = context.request.params["subtaskId"]?.trim().orEmpty()
        if (taskId.isBlank() || subtaskId.isBlank()) {
            return PluginActionResult.Failure("缺少任务或子任务 ID")
        }
        val record = storage.get(COLLECTION, taskId)
            ?: return PluginActionResult.Failure("任务不存在")
        val memo = runCatching { json.decodeFromString<MemoEntry>(record.payload) }.getOrElse {
            return PluginActionResult.Failure("任务数据损坏")
        }
        val target = memo.subtasks.firstOrNull { it.id == subtaskId }
            ?: return PluginActionResult.Failure("子任务不存在")
        val nextDone = !target.done
        val updated = memo.copy(
            subtasks = memo.subtasks.map {
                if (it.id == subtaskId) it.copy(done = nextDone) else it
            },
            updatedAt = System.currentTimeMillis(),
        )
        return if (storage.update(COLLECTION, taskId, json.encodeToString(updated))) {
            val allCompletedNow = nextDone &&
                updated.subtasks.isNotEmpty() &&
                updated.subtaskDone == updated.subtaskTotal &&
                updated.completedAt == null
            if (allCompletedNow) {
                PluginActionResult.Refresh(
                    message = "全部子任务已完成！",
                    undoLabel = "完成主任务",
                    undoAction = PluginAction.Host(ACTION_COMPLETE, mapOf("id" to taskId)),
                )
            } else {
                PluginActionResult.Refresh(if (nextDone) "已勾选子任务" else "已取消勾选")
            }
        } else {
            PluginActionResult.Failure("任务不存在")
        }
    }

    private fun deleteSubtask(context: PluginActionContext): PluginActionResult {
        val storage = context.storage
            ?: return PluginActionResult.Failure("插件未获得私有存储授权")
        val taskId = context.request.params["id"]?.trim().orEmpty()
        val subtaskId = context.request.params["subtaskId"]?.trim().orEmpty()
        if (taskId.isBlank() || subtaskId.isBlank()) {
            return PluginActionResult.Failure("缺少任务或子任务 ID")
        }
        val record = storage.get(COLLECTION, taskId)
            ?: return PluginActionResult.Failure("任务不存在")
        val memo = runCatching { json.decodeFromString<MemoEntry>(record.payload) }.getOrElse {
            return PluginActionResult.Failure("任务数据损坏")
        }
        val removedIndex = memo.subtasks.indexOfFirst { it.id == subtaskId }
        if (removedIndex < 0) {
            return PluginActionResult.Failure("子任务不存在")
        }
        val removed = memo.subtasks[removedIndex]
        val updated = memo.copy(
            subtasks = memo.subtasks.filterNot { it.id == subtaskId },
            updatedAt = System.currentTimeMillis(),
        )
        return if (storage.update(COLLECTION, taskId, json.encodeToString(updated))) {
            PluginActionResult.Refresh(
                message = "已删除子任务",
                undoLabel = "撤销",
                undoAction = PluginAction.Host(
                    ACTION_RESTORE_SUBTASK,
                    mapOf(
                        "id" to taskId,
                        "subtaskId" to removed.id,
                        "subtaskTitle" to removed.title,
                        "done" to removed.done.toString(),
                        "index" to removedIndex.toString(),
                    ),
                ),
            )
        } else {
            PluginActionResult.Failure("任务不存在")
        }
    }

    private fun restoreSubtask(context: PluginActionContext): PluginActionResult {
        val storage = context.storage
            ?: return PluginActionResult.Failure("插件未获得私有存储授权")
        val params = context.request.params
        val taskId = params["id"]?.trim().orEmpty()
        val subtaskId = params["subtaskId"]?.trim().orEmpty()
        val title = params["subtaskTitle"]?.trim().orEmpty()
        if (taskId.isBlank() || subtaskId.isBlank() || title.isBlank()) {
            return PluginActionResult.Failure("缺少恢复子任务参数")
        }
        val record = storage.get(COLLECTION, taskId)
            ?: return PluginActionResult.Failure("任务不存在")
        val memo = runCatching { json.decodeFromString<MemoEntry>(record.payload) }.getOrElse {
            return PluginActionResult.Failure("任务数据损坏")
        }
        if (memo.subtasks.any { it.id == subtaskId }) {
            return PluginActionResult.Refresh("子任务已存在")
        }
        if (memo.subtasks.size >= SUBTASK_MAX_COUNT) {
            return PluginActionResult.Failure("子任务数量已达上限")
        }
        val done = params["done"]?.toBooleanStrictOrNull() ?: false
        val insertIndex = (params["index"]?.toIntOrNull() ?: memo.subtasks.size)
            .coerceIn(0, memo.subtasks.size)
        val restored = Subtask(id = subtaskId, title = title.take(SUBTASK_TITLE_MAX_LENGTH), done = done)
        val mutable = memo.subtasks.toMutableList()
        mutable.add(insertIndex, restored)
        val updated = memo.copy(subtasks = mutable, updatedAt = System.currentTimeMillis())
        return if (storage.update(COLLECTION, taskId, json.encodeToString(updated))) {
            PluginActionResult.Refresh("已撤销删除")
        } else {
            PluginActionResult.Failure("任务不存在")
        }
    }

    private fun moveSubtask(context: PluginActionContext): PluginActionResult {
        val storage = context.storage
            ?: return PluginActionResult.Failure("插件未获得私有存储授权")
        val params = context.request.params
        val taskId = params["id"]?.trim().orEmpty()
        val subtaskId = params["subtaskId"]?.trim().orEmpty()
        val direction = params["direction"]?.trim().orEmpty()
        if (taskId.isBlank() || subtaskId.isBlank() || direction !in setOf("up", "down")) {
            return PluginActionResult.Failure("排序参数不合法")
        }
        val record = storage.get(COLLECTION, taskId)
            ?: return PluginActionResult.Failure("任务不存在")
        val memo = runCatching { json.decodeFromString<MemoEntry>(record.payload) }.getOrElse {
            return PluginActionResult.Failure("任务数据损坏")
        }
        val currentIdx = memo.subtasks.indexOfFirst { it.id == subtaskId }
        if (currentIdx < 0) return PluginActionResult.Failure("子任务不存在")
        val target = memo.subtasks[currentIdx]
        // 仅在同完成状态组内交换，保持与分组列表所见顺序完全一致。
        val sameGroupIndices = memo.subtasks.indices.filter { memo.subtasks[it].done == target.done }
        val posInGroup = sameGroupIndices.indexOf(currentIdx)
        val swapPosInGroup = if (direction == "up") posInGroup - 1 else posInGroup + 1
        if (swapPosInGroup !in sameGroupIndices.indices) {
            return PluginActionResult.Refresh(if (direction == "up") "已在最前" else "已在最后")
        }
        val swapIdx = sameGroupIndices[swapPosInGroup]
        val mutable = memo.subtasks.toMutableList()
        val temp = mutable[currentIdx]
        mutable[currentIdx] = mutable[swapIdx]
        mutable[swapIdx] = temp
        val updated = memo.copy(subtasks = mutable, updatedAt = System.currentTimeMillis())
        return if (storage.update(COLLECTION, taskId, json.encodeToString(updated))) {
            PluginActionResult.Refresh(if (direction == "up") "已上移" else "已下移")
        } else {
            PluginActionResult.Failure("任务不存在")
        }
    }
}
