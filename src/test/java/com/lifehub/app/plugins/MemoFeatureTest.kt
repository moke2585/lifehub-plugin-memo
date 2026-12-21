package com.lifehub.app.plugins

import com.lifehub.app.plugin.runtime.dataSourceKey
import com.lifehub.app.plugins.testing.FakePluginStorage
import com.lifehub.pluginapi.PluginAction
import com.lifehub.pluginapi.PluginActionContext
import com.lifehub.pluginapi.PluginActionRequest
import com.lifehub.pluginapi.PluginActionResult
import com.lifehub.pluginapi.PluginDataResult
import com.lifehub.pluginapi.PluginPageDataContext
import com.lifehub.pluginapi.PluginPageDataRequest
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

class MemoFeatureTest {

    private val storage = FakePluginStorage()
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun repeatTaskSpawnsNextOccurrenceAndResetsSubtasks() {
        val deadline = LocalDate.now().plusDays(2).toString()
        save(
            title = "写周报",
            body = "汇总本周进展",
            priority = 5,
            emoji = "📌",
            deadline = deadline,
            repeat = REPEAT_WEEKLY,
        )
        val item = loadItems().items.single()
        assertEquals("每周", item.badge)
        assertTrue(item.subtitle.contains("每周重复"))
        val edit = item.actions.first().action as PluginAction.Navigate
        assertEquals(REPEAT_WEEKLY, edit.params["repeat"])

        val taskId = item.id
        handle(MemoPlugin.ACTION_SAVE_SUBTASK, mapOf("id" to taskId, "subtaskTitle" to "收集数据"))
        handle(MemoPlugin.ACTION_SAVE_SUBTASK, mapOf("id" to taskId, "subtaskTitle" to "写总结"))
        val firstSubtaskId = loadMemos().first { it.id == taskId }.subtasks.first().id
        handle(
            MemoPlugin.ACTION_TOGGLE_SUBTASK,
            mapOf("id" to taskId, "subtaskId" to firstSubtaskId),
        )

        assertTrue(
            handle(MemoPlugin.ACTION_COMPLETE, mapOf("id" to taskId)) is
                PluginActionResult.Refresh,
        )

        val memos = loadMemos()
        assertEquals(2, memos.size)
        val original = memos.first { it.id == taskId }
        val next = memos.first { it.id != taskId }
        assertTrue(original.completedAt != null)
        assertEquals(next.id, original.spawnedNextId)
        assertNull(next.completedAt)
        assertEquals("写周报", next.title)
        assertEquals("汇总本周进展", next.body)
        assertEquals(5, next.priority)
        assertEquals("📌", next.emoji)
        assertEquals(REPEAT_WEEKLY, next.repeat)
        assertEquals(LocalDate.parse(deadline).plusDays(7).toString(), next.deadline)
        assertEquals(listOf("收集数据", "写总结"), next.subtasks.map { it.title })
        assertFalse(next.subtasks.any { it.done })
    }

    @Test
    fun repeatCompletionIsIdempotentAcrossRepeatedClicksAndReopen() {
        save(
            title = "每天喝水",
            deadline = LocalDate.now().plusDays(1).toString(),
            repeat = REPEAT_DAILY,
        )
        val taskId = loadMemos().single().id

        assertTrue(
            handle(MemoPlugin.ACTION_COMPLETE, mapOf("id" to taskId)) is
                PluginActionResult.Refresh,
        )
        assertTrue(
            handle(MemoPlugin.ACTION_COMPLETE, mapOf("id" to taskId)) is
                PluginActionResult.Refresh,
        )
        assertEquals(2, loadMemos().size)

        // 撤销完成后再次完成，不应再生成第三期。
        assertTrue(
            handle(MemoPlugin.ACTION_REOPEN, mapOf("id" to taskId)) is
                PluginActionResult.Refresh,
        )
        assertTrue(
            handle(MemoPlugin.ACTION_COMPLETE, mapOf("id" to taskId)) is
                PluginActionResult.Refresh,
        )
        assertEquals(2, loadMemos().size)
        val original = loadMemos().first { it.id == taskId }
        assertNotNull(original.completedAt)
        assertNotNull(original.spawnedNextId)
    }

    @Test
    fun repeatRulesAdvanceDeadlineByPeriod() {
        save(title = "日任务", deadline = "2026-12-21", repeat = REPEAT_DAILY)
        save(title = "月任务", deadline = "2026-01-31", repeat = REPEAT_MONTHLY)
        save(title = "不重复", deadline = "2026-12-21")

        val byTitle = loadMemos().associateBy { it.title }
        assertTrue(
            handle(MemoPlugin.ACTION_COMPLETE, mapOf("id" to byTitle.getValue("日任务").id)) is
                PluginActionResult.Refresh,
        )
        assertTrue(
            handle(MemoPlugin.ACTION_COMPLETE, mapOf("id" to byTitle.getValue("月任务").id)) is
                PluginActionResult.Refresh,
        )
        assertTrue(
            handle(MemoPlugin.ACTION_COMPLETE, mapOf("id" to byTitle.getValue("不重复").id)) is
                PluginActionResult.Refresh,
        )

        val memos = loadMemos()
        assertEquals(5, memos.size)
        val dailyNext = memos.first { it.title == "日任务" && it.completedAt == null }
        assertEquals("2026-12-22", dailyNext.deadline)
        val monthlyNext = memos.first { it.title == "月任务" && it.completedAt == null }
        assertEquals("2026-02-28", monthlyNext.deadline)
        assertEquals(1, memos.count { it.title == "不重复" })
    }

    @Test
    fun editChangesRepeatRuleAndRejectsInvalidValue() {
        save(title = "任务", deadline = "2026-12-21")
        val taskId = loadMemos().single().id
        assertEquals(REPEAT_NONE, loadMemos().single().repeat)

        assertTrue(
            save(id = taskId, title = "任务", deadline = "2026-12-21", repeat = REPEAT_MONTHLY) is
                PluginActionResult.Navigate,
        )
        assertEquals(REPEAT_MONTHLY, loadMemos().single().repeat)

        // 旧页面未提交 repeat 时沿用已保存的规则。
        save(id = taskId, title = "任务改名", deadline = "2026-12-21")
        assertEquals("任务改名", loadMemos().single().title)
        assertEquals(REPEAT_MONTHLY, loadMemos().single().repeat)

        val invalid = save(
            id = taskId,
            title = "任务改名",
            deadline = "2026-12-21",
            repeat = "yearly",
        )
        assertTrue(invalid is PluginActionResult.Failure)
        assertEquals(REPEAT_MONTHLY, loadMemos().single().repeat)
    }

    @Test
    fun taskReminderSavesSchedulesAndFiresOnlyOnce() {
        val remindDate = LocalDate.now().plusDays(2)
        val remindTime = "08:30"
        save(
            title = "交电费",
            remindDate = remindDate.toString(),
            remindTime = remindTime,
        )
        val expected = remindDate.atTime(8, 30)
            .atZone(ZoneId.systemDefault())
            .toInstant()
            .toEpochMilli()
        val memo = loadMemos().single()
        assertEquals(expected, memo.remindAt)
        assertNull(memo.remindedAt)

        val item = loadItems().items.single()
        assertTrue(item.subtitle.contains("提醒"))
        val edit = item.actions.first().action as PluginAction.Navigate
        assertEquals(remindDate.toString(), edit.params["remindDate"])
        assertEquals(remindTime, edit.params["remindTime"])

        val now = System.currentTimeMillis()
        val schedule = MemoPlugin.querySchedule(storage, now)
        assertTrue(schedule.enabled)
        assertEquals(expected, schedule.nextRunAt)

        val fired = MemoPlugin.runScheduledTask(storage, expected)
        val notification = requireNotNull(fired.notification)
        assertTrue(notification.title.contains("任务提醒"))
        assertTrue(notification.body.contains("交电费"))
        assertEquals(0L, fired.nextRunAt)
        assertEquals(expected, loadMemos().single().remindedAt)

        // 同一到点回调再次触发时不再重复通知。
        val again = MemoPlugin.runScheduledTask(storage, expected)
        assertNull(again.notification)
        assertEquals(0L, again.nextRunAt)
    }

    @Test
    fun taskReminderCanBeClearedAndRescheduled() {
        val remindDate = LocalDate.now().plusDays(2)
        save(title = "体检", remindDate = remindDate.toString(), remindTime = "09:00")
        val taskId = loadMemos().single().id

        // 清除提醒日期。
        save(id = taskId, title = "体检", remindDate = "", remindTime = "09:00")
        assertNull(loadMemos().single().remindAt)
        assertFalse(loadItems().items.single().subtitle.contains("提醒"))
        assertFalse(MemoPlugin.querySchedule(storage).enabled)

        // 重新设置并触发。
        save(id = taskId, title = "体检", remindDate = remindDate.toString(), remindTime = "09:00")
        val remindAt = loadMemos().single().remindAt!!
        val fired = MemoPlugin.runScheduledTask(storage, remindAt)
        assertNotNull(fired.notification)
        assertEquals(remindAt, loadMemos().single().remindedAt)

        // 仅修改标题、提醒时间不变时不重置已提醒状态。
        save(id = taskId, title = "体检改名", remindDate = remindDate.toString(), remindTime = "09:00")
        assertEquals("体检改名", loadMemos().single().title)
        assertEquals(remindAt, loadMemos().single().remindedAt)
        assertNull(MemoPlugin.runScheduledTask(storage, remindAt).notification)

        // 修改提醒时间后重新进入待提醒状态。
        save(id = taskId, title = "体检改名", remindDate = remindDate.toString(), remindTime = "10:00")
        val newRemindAt = loadMemos().single().remindAt!!
        assertTrue(newRemindAt > remindAt)
        assertNull(loadMemos().single().remindedAt)
        assertNotNull(MemoPlugin.runScheduledTask(storage, newRemindAt).notification)
    }

    @Test
    fun taskReminderValidatesDateTimeAndSkipsCompletedTasks() {
        assertTrue(
            save(title = "任务", remindDate = "2026/12/20", remindTime = "09:00") is
                PluginActionResult.Failure,
        )
        assertTrue(
            save(
                title = "任务",
                remindDate = LocalDate.now().plusDays(1).toString(),
                remindTime = "25:00",
            ) is PluginActionResult.Failure,
        )

        val remindDate = LocalDate.now().plusDays(1)
        save(title = "已完成任务", remindDate = remindDate.toString(), remindTime = "09:00")
        val taskId = loadMemos().single().id
        handle(MemoPlugin.ACTION_COMPLETE, mapOf("id" to taskId))

        val remindAt = remindDate.atTime(9, 0)
            .atZone(ZoneId.systemDefault())
            .toInstant()
            .toEpochMilli()
        assertFalse(MemoPlugin.querySchedule(storage).enabled)
        assertNull(MemoPlugin.runScheduledTask(storage, remindAt).notification)
    }

    @Test
    fun taskReminderCoexistsWithDailyReminderWithoutDuplicates() {
        handle(MemoPlugin.ACTION_SET_REMINDER_ENABLED, mapOf("remindEnabled" to "true"))
        handle(MemoPlugin.ACTION_SET_REMINDER_TIME, mapOf("remindTime" to "09:00"))
        val date = LocalDate.of(2030, 1, 15)
        save(title = "提交报告", remindDate = date.toString(), remindTime = "10:00")
        val zone = ZoneId.systemDefault()
        fun epoch(day: LocalDate, hour: Int, minute: Int): Long =
            day.atTime(hour, minute).atZone(zone).toInstant().toEpochMilli()

        val dailyAt = epoch(date, 9, 0)
        val taskAt = epoch(date, 10, 0)
        val fixedNow = epoch(date, 8, 0)

        assertEquals(dailyAt, MemoPlugin.querySchedule(storage, fixedNow).nextRunAt)

        val dailyResult = MemoPlugin.runScheduledTask(storage, dailyAt)
        val dailyNotification = requireNotNull(dailyResult.notification)
        assertTrue(dailyNotification.body.contains("提交报告"))
        assertEquals(taskAt, dailyResult.nextRunAt)
        assertNull(loadMemos().single().remindedAt)

        assertEquals(taskAt, MemoPlugin.querySchedule(storage, dailyAt).nextRunAt)

        val taskResult = MemoPlugin.runScheduledTask(storage, taskAt)
        val taskNotification = requireNotNull(taskResult.notification)
        assertEquals("任务提醒 · 1 项", taskNotification.title)
        assertEquals(1, taskNotification.body.lines().size)
        assertTrue(taskNotification.body.contains("提交报告"))
        assertEquals(taskAt, loadMemos().single().remindedAt)
        assertEquals(epoch(date.plusDays(1), 9, 0), taskResult.nextRunAt)
    }

    @Test
    fun subtasksSupportAddToggleRenameDeleteAndProgress() {
        val deadline = LocalDate.now().plusDays(3).toString()
        save(title = "装修", deadline = deadline)
        val taskId = loadMemos().single().id

        // 新建任务未保存时不能进入子任务管理。
        assertTrue(
            handle(MemoPlugin.ACTION_OPEN_SUBTASKS, mapOf("id" to "")) is
                PluginActionResult.Failure,
        )
        val open = handle(MemoPlugin.ACTION_OPEN_SUBTASKS, mapOf("id" to taskId))
        assertTrue(open is PluginActionResult.Navigate)
        open as PluginActionResult.Navigate
        assertEquals("subtasks", open.pageId)
        assertEquals(taskId, open.params["id"])

        assertTrue(
            handle(
                MemoPlugin.ACTION_SAVE_SUBTASK,
                mapOf("id" to taskId, "subtaskTitle" to "买建材"),
            ) is PluginActionResult.Refresh,
        )
        assertTrue(
            handle(
                MemoPlugin.ACTION_SAVE_SUBTASK,
                mapOf("id" to taskId, "subtaskTitle" to "联系工长"),
            ) is PluginActionResult.Refresh,
        )
        val first = loadMemos().single().subtasks.first()

        assertTrue(
            handle(
                MemoPlugin.ACTION_TOGGLE_SUBTASK,
                mapOf("id" to taskId, "subtaskId" to first.id),
            ) is PluginActionResult.Refresh,
        )

        val subtaskData = loadSubtasks(taskId)
        assertEquals(2, subtaskData.items.size)
        val doneItem = subtaskData.items.first { it.title == "买建材" }
        assertTrue(doneItem.completed)
        assertEquals("☑", doneItem.leadingText)
        assertTrue(subtaskData.items.any { !it.completed && it.leadingText == "☐" })
        val progressMetric = subtaskData.metrics.last()
        assertEquals("1/2", progressMetric.value)
        assertEquals(0.5f, progressMetric.ratio!!, 0.0001f)
        val doneItemActions = doneItem.actions.map { it.label }
        assertEquals(listOf("取消完成", "重命名", "删除"), doneItemActions)

        // 任务列表卡片显示子任务完成率与进度条数据。
        val card = loadItems().items.single()
        assertEquals(0.5f, card.progress!!, 0.0001f)
        assertEquals("1/2", card.progressLabel)
        assertTrue(card.subtitle.contains("子任务 1/2"))

        // 首页摘要数据源展示子任务完成率。
        val summary = loadSummary()
        val summaryMetric = summary.metrics.first { it.label == "子任务完成" }
        assertEquals("1/2", summaryMetric.value)
        assertEquals(0.5f, summaryMetric.ratio!!, 0.0001f)

        // 重命名后返回只带任务 id 的页面参数，退出重命名状态。
        val renamed = handle(
            MemoPlugin.ACTION_SAVE_SUBTASK,
            mapOf("id" to taskId, "subtaskId" to first.id, "subtaskTitle" to "买涂料"),
        )
        assertTrue(renamed is PluginActionResult.Navigate)
        renamed as PluginActionResult.Navigate
        assertEquals("subtasks", renamed.pageId)
        assertFalse(renamed.params.containsKey("subtaskId"))
        val afterRename = loadMemos().single().subtasks.first { it.id == first.id }
        assertEquals("买涂料", afterRename.title)
        assertTrue(afterRename.done)

        // 编辑任务保存时保留子任务。
        save(id = taskId, title = "装修改名", deadline = deadline, repeat = REPEAT_NONE)
        assertEquals(2, loadMemos().single().subtasks.size)
        assertEquals("装修改名", loadMemos().single().title)

        val second = loadMemos().single().subtasks.first { it.title == "联系工长" }
        assertTrue(
            handle(
                MemoPlugin.ACTION_DELETE_SUBTASK,
                mapOf("id" to taskId, "subtaskId" to second.id),
            ) is PluginActionResult.Refresh,
        )
        assertEquals(1, loadMemos().single().subtasks.size)
    }

    @Test
    fun subtaskValidationAndLegacyDataDefaults() {
        save(title = "任务")
        val taskId = loadMemos().single().id
        assertTrue(
            handle(MemoPlugin.ACTION_SAVE_SUBTASK, mapOf("id" to taskId, "subtaskTitle" to "  ")) is
                PluginActionResult.Failure,
        )
        assertTrue(
            handle(
                MemoPlugin.ACTION_SAVE_SUBTASK,
                mapOf("id" to taskId, "subtaskTitle" to "字".repeat(101)),
            ) is PluginActionResult.Failure,
        )
        assertTrue(
            handle(
                MemoPlugin.ACTION_TOGGLE_SUBTASK,
                mapOf("id" to taskId, "subtaskId" to "missing"),
            ) is PluginActionResult.Failure,
        )
        assertTrue(
            handle(
                MemoPlugin.ACTION_DELETE_SUBTASK,
                mapOf("id" to taskId, "subtaskId" to "missing"),
            ) is PluginActionResult.Failure,
        )
        assertEquals("任务不存在", loadSubtasks("missing").emptyTitle)

        // 旧版本任务 payload 没有 repeat / subtasks / remindAt 字段，按默认值处理。
        val legacyPayload = """{"id":"legacy","title":"旧任务","createdAt":1,"updatedAt":1}"""
        storage.insert("memos", legacyPayload, "legacy")
        val legacy = loadMemos().first { it.id == "legacy" }
        assertEquals(REPEAT_NONE, legacy.repeat)
        assertTrue(legacy.subtasks.isEmpty())
        assertNull(legacy.remindAt)
        assertNull(legacy.remindedAt)
        assertNull(legacy.spawnedNextId)
        val legacyItem = loadItems().items.first { it.id == "legacy" }
        assertNull(legacyItem.progress)
        assertEquals("", legacyItem.progressLabel)
        assertEquals("", legacyItem.badge)
    }

    @Test
    fun autoCompleteOverdueOnRepeatingTaskSpawnsNextOccurrence() {
        handle(
            MemoPlugin.ACTION_SET_AUTO_COMPLETE_OVERDUE,
            mapOf("autoCompleteOverdue" to "true"),
        )
        val today = LocalDate.now()
        save(
            title = "每日打卡",
            deadline = today.minusDays(2).toString(),
            repeat = REPEAT_DAILY,
        )
        val originalId = loadMemos().single().id

        loadItems()

        val memos = loadMemos()
        assertEquals(2, memos.size)
        val original = memos.first { it.id == originalId }
        val next = memos.first { it.id != originalId }
        assertNotNull(original.completedAt)
        assertEquals(next.id, original.spawnedNextId)
        assertNull(next.completedAt)
        assertEquals(today.toString(), next.deadline)
        assertEquals(REPEAT_DAILY, next.repeat)
    }

    private fun save(
        title: String,
        body: String = "",
        priority: Int? = null,
        emoji: String? = null,
        deadline: String? = null,
        repeat: String? = null,
        remindDate: String? = null,
        remindTime: String? = null,
        id: String? = null,
    ): PluginActionResult {
        val params = buildMap {
            put("title", title)
            id?.let { put("id", it) }
            if (body.isNotEmpty()) put("body", body)
            priority?.let { put("priority", it.toString()) }
            emoji?.let { put("emoji", it) }
            deadline?.let { put("deadline", it) }
            repeat?.let { put("repeat", it) }
            remindDate?.let { put("remindDate", it) }
            remindTime?.let { put("remindTime", it) }
        }
        return handle(MemoPlugin.ACTION_SAVE, params)
    }

    private fun handle(
        actionId: String,
        params: Map<String, String> = emptyMap(),
    ): PluginActionResult =
        MemoPlugin.actionHandlers.getValue(actionId).handle(
            PluginActionContext(
                request = PluginActionRequest(
                    pluginId = MemoPlugin.PLUGIN_ID,
                    pageId = "edit",
                    actionId = actionId,
                    params = params,
                ),
                storage = storage,
            ),
        )

    private fun loadMemos(): List<MemoEntry> =
        storage.list("memos", 200, 0).map { Json.decodeFromString<MemoEntry>(it.payload) }

    private fun loadItems(params: Map<String, String> = emptyMap()): PluginDataResult =
        MemoPlugin.dataHandlers
            .getValue(dataSourceKey(MemoPlugin.PLUGIN_ID, MemoPlugin.SOURCE_ENTRIES))
            .load(
                PluginPageDataContext(
                    request = PluginPageDataRequest(
                        pluginId = MemoPlugin.PLUGIN_ID,
                        pageId = "list",
                        sourceId = MemoPlugin.SOURCE_ENTRIES,
                        params = mapOf("filter" to MemoPlugin.FILTER_ALL) + params,
                    ),
                    storage = storage,
                ),
            )

    private fun loadSummary(): PluginDataResult =
        MemoPlugin.dataHandlers
            .getValue(dataSourceKey(MemoPlugin.PLUGIN_ID, MemoPlugin.SOURCE_SUMMARY))
            .load(
                PluginPageDataContext(
                    request = PluginPageDataRequest(
                        pluginId = MemoPlugin.PLUGIN_ID,
                        pageId = "home",
                        sourceId = MemoPlugin.SOURCE_SUMMARY,
                    ),
                    storage = storage,
                ),
            )

    private fun loadSubtasks(taskId: String): PluginDataResult =
        MemoPlugin.dataHandlers
            .getValue(dataSourceKey(MemoPlugin.PLUGIN_ID, MemoPlugin.SOURCE_SUBTASKS))
            .load(
                PluginPageDataContext(
                    request = PluginPageDataRequest(
                        pluginId = MemoPlugin.PLUGIN_ID,
                        pageId = "subtasks",
                        sourceId = MemoPlugin.SOURCE_SUBTASKS,
                        params = mapOf("id" to taskId),
                    ),
                    storage = storage,
                ),
            )
}
