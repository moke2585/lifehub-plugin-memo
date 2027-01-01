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
        // 待完成在前，已完成自动沉底。
        assertEquals(listOf("联系工长", "买建材"), subtaskData.items.map { it.title })
        val doneItem = subtaskData.items.first { it.title == "买建材" }
        assertTrue(doneItem.completed)
        assertEquals("☑", doneItem.leadingText)
        assertEquals("已完成（1）", doneItem.groupTitle)
        assertTrue(subtaskData.items.any { !it.completed && it.leadingText == "☐" })
        val progressMetric = subtaskData.metrics.first { it.label == "子任务完成" }
        assertEquals("1/2", progressMetric.value)
        assertEquals(0.5f, progressMetric.ratio!!, 0.0001f)
        val doneItemActions = doneItem.actions.map { it.label }
        assertEquals(listOf("取消完成", "重命名", "删除"), doneItemActions)
        assertEquals(0.4f, doneItem.swipeRightAction?.swipePositionalThreshold!!, 0.0001f)
        assertEquals(0.4f, doneItem.swipeLeftAction?.swipePositionalThreshold!!, 0.0001f)

        // 任务列表卡片显示子任务完成率、进度条，并在三点菜单给出子任务直达入口。
        val card = loadItems().items.single()
        assertEquals(0.5f, card.progress!!, 0.0001f)
        assertEquals("1/2", card.progressLabel)
        assertTrue(card.subtitle.contains("子任务 1/2"))
        assertTrue(card.actions.any { it.label == "子任务 1/2" })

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

    @Test
    fun reminderScheduleDaysRespectWeekdaysAndWeekendsAndResetOnTimeChange() {
        val zone = ZoneId.systemDefault()
        // 2027-01-01 为周五，晚上 20:00 后工作日模式应直接跳到下周一 2027-01-04 09:00。
        val fridayNight = LocalDateTime.of(2027, 1, 1, 20, 0)
        val weekdayNext = MemoPlugin.nextReminderRunAt(
            MemoSettings(
                enabled = true,
                hour = 9,
                minute = 0,
                scheduleDays = REMINDER_DAYS_WEEKDAYS,
            ),
            fridayNight,
        )!!
        assertEquals(
            LocalDateTime.of(2027, 1, 4, 9, 0),
            Instant.ofEpochMilli(weekdayNext).atZone(zone).toLocalDateTime(),
        )

        // 周末模式在周五晚应跳到周六 2027-01-02 09:00。
        val weekendNext = MemoPlugin.nextReminderRunAt(
            MemoSettings(
                enabled = true,
                hour = 9,
                minute = 0,
                scheduleDays = REMINDER_DAYS_WEEKENDS,
            ),
            fridayNight,
        )!!
        assertEquals(
            LocalDateTime.of(2027, 1, 2, 9, 0),
            Instant.ofEpochMilli(weekendNext).atZone(zone).toLocalDateTime(),
        )

        // 工作日模式在周六被唤醒时不会误发每日提醒。
        handle(MemoPlugin.ACTION_SET_REMINDER_ENABLED, mapOf("remindEnabled" to "true"))
        handle(MemoPlugin.ACTION_SET_REMINDER_DAYS, mapOf("remindDays" to REMINDER_DAYS_WEEKDAYS))
        handle(MemoPlugin.ACTION_SET_REMINDER_TIME, mapOf("remindTime" to "09:00"))
        save(title = "工作日待办", deadline = LocalDate.of(2027, 1, 2).toString())
        val saturdayAtNine = LocalDateTime.of(2027, 1, 2, 9, 0).atZone(zone).toInstant().toEpochMilli()
        val satResult = MemoPlugin.runScheduledTask(storage, saturdayAtNine)
        assertNull(satResult.notification)
        assertEquals(
            LocalDateTime.of(2027, 1, 4, 9, 0),
            Instant.ofEpochMilli(satResult.nextRunAt).atZone(zone).toLocalDateTime(),
        )

        // 常用时段预设同步时间并清空今日已发记录。
        val presetRes = handle(
            MemoPlugin.ACTION_SET_REMINDER_TIME_PRESET,
            mapOf("remindTimePreset" to "18:00"),
        )
        assertTrue(presetRes is PluginActionResult.Navigate)
        presetRes as PluginActionResult.Navigate
        assertEquals("settings", presetRes.pageId)
        assertEquals("18:00", presetRes.params["remindTime"])
        val settings = MemoPlugin.loadSettings(storage)
        assertEquals(18, settings.hour)
        assertEquals(0, settings.minute)
        assertNull(settings.lastDailyFiredDate)
    }

    @Test
    fun reminderPreviewShowsExpectedNotificationOrQuietHint() {
        val disabled = handle(MemoPlugin.ACTION_PREVIEW_REMINDER)
        assertTrue(disabled is PluginActionResult.ShowMessage)
        assertTrue((disabled as PluginActionResult.ShowMessage).message.contains("尚未开启"))

        handle(MemoPlugin.ACTION_SET_REMINDER_ENABLED, mapOf("remindEnabled" to "true"))
        val emptyPreview = handle(MemoPlugin.ACTION_PREVIEW_REMINDER)
        assertTrue(emptyPreview is PluginActionResult.ShowMessage)
        assertTrue((emptyPreview as PluginActionResult.ShowMessage).message.contains("静默跳过"))

        save(title = "提交报销单", deadline = LocalDate.now().toString())
        val withTasks = handle(MemoPlugin.ACTION_PREVIEW_REMINDER)
        assertTrue(withTasks is PluginActionResult.ShowMessage)
        assertTrue((withTasks as PluginActionResult.ShowMessage).message.contains("提交报销单"))
    }

    @Test
    fun taskRemindPresetsRejectPastTimesAndShowRemindedStatus() {
        val deadline = LocalDate.now().plusDays(3)
        // 无截止日期时不能选截止当天提醒。
        assertTrue(
            handle(
                MemoPlugin.ACTION_SAVE,
                mapOf("title" to "日常任务", "remindPreset" to REMIND_PRESET_DEADLINE_DAY),
            ) is PluginActionResult.Failure,
        )

        // 选提前 1 天 + 10:30 自动绑定到截止前一天 10:30。
        assertTrue(
            handle(
                MemoPlugin.ACTION_SAVE,
                mapOf(
                    "title" to "交税",
                    "deadline" to deadline.toString(),
                    "remindPreset" to REMIND_PRESET_DEADLINE_BEFORE_1D,
                    "remindTime" to "10:30",
                ),
            ) is PluginActionResult.Navigate,
        )
        val memo = loadMemos().single()
        val expectedRemindAt = deadline.minusDays(1).atTime(10, 30)
            .atZone(ZoneId.systemDefault())
            .toInstant()
            .toEpochMilli()
        assertEquals(expectedRemindAt, memo.remindAt)

        // 再次进入编辑页时自动识别回填为 deadline_before_1d。
        val editAction = loadItems().items.single().actions.first().action as PluginAction.Navigate
        assertEquals(REMIND_PRESET_DEADLINE_BEFORE_1D, editAction.params["remindPreset"])

        // 新设过去时间被温和拦截，防止保存后立刻弹窗。
        val yesterday = LocalDate.now().minusDays(1).toString()
        val pastAttempt = handle(
            MemoPlugin.ACTION_SAVE,
            mapOf(
                "title" to "过时提醒",
                "remindPreset" to REMIND_PRESET_CUSTOM,
                "remindDate" to yesterday,
                "remindTime" to "08:00",
            ),
        )
        assertTrue(pastAttempt is PluginActionResult.Failure)
        assertTrue((pastAttempt as PluginActionResult.Failure).message.contains("已过"))

        // 触发提醒后列表副标题显示「已提醒」而非过期的提醒时间。
        MemoPlugin.runScheduledTask(storage, expectedRemindAt)
        val afterFiredItem = loadItems().items.single()
        assertTrue(afterFiredItem.subtitle.contains("已提醒"))
        assertFalse(afterFiredItem.subtitle.contains("提醒 10:30"))
    }

    @Test
    fun quickAddSetsReminderFromParsedTimeAndDefaultTaskPolicy() {
        val tomorrow = LocalDate.now().plusDays(1)
        val withTime = handle(
            MemoPlugin.ACTION_QUICK_ADD,
            mapOf("quick" to "明天 18:00 交报告 p5"),
        )
        assertTrue(withTime is PluginActionResult.Refresh)
        assertTrue((withTime as PluginActionResult.Refresh).message.orEmpty().contains("提醒"))
        val reportMemo = loadMemos().first { it.title == "交报告 18:00" }
        val expectedReportRemind = tomorrow.atTime(18, 0)
            .atZone(ZoneId.systemDefault())
            .toInstant()
            .toEpochMilli()
        assertEquals(expectedReportRemind, reportMemo.remindAt)

        // 未写具体时间时，遵循全局「带截止日期任务默认提醒」策略。
        handle(
            MemoPlugin.ACTION_SET_DEFAULT_TASK_REMIND,
            mapOf("defaultTaskRemind" to DEFAULT_TASK_REMIND_SAME_DAY),
        )
        val deadlineOnly = handle(
            MemoPlugin.ACTION_QUICK_ADD,
            mapOf("quick" to "后天 拿快递"),
        )
        assertTrue(deadlineOnly is PluginActionResult.Refresh)
        assertTrue((deadlineOnly as PluginActionResult.Refresh).message.orEmpty().contains("提醒"))
        val parcelMemo = loadMemos().first { it.title == "拿快递" }
        val expectedParcelRemind = LocalDate.now().plusDays(2).atTime(9, 0)
            .atZone(ZoneId.systemDefault())
            .toInstant()
            .toEpochMilli()
        assertEquals(expectedParcelRemind, parcelMemo.remindAt)
    }

    @Test
    fun openSubtasksAutoSavesNewTaskAndDraftChanges() {
        // 新建任务填了标题即可直接进入子任务，无需先保存再回列表找任务。
        val fromNew = handle(
            MemoPlugin.ACTION_OPEN_SUBTASKS,
            mapOf(
                "title" to "出差准备",
                "priority" to "4",
                "pinned" to "true",
            ),
        )
        assertTrue(fromNew is PluginActionResult.Navigate)
        fromNew as PluginActionResult.Navigate
        assertEquals("subtasks", fromNew.pageId)
        val taskId = fromNew.params["id"]!!
        val created = loadMemos().single()
        assertEquals(taskId, created.id)
        assertEquals("出差准备", created.title)
        assertEquals(4, created.priority)
        assertTrue(created.pinned)

        // 编辑已有任务修改标题后直接进子任务，修改会被自动保存。
        val fromEdit = handle(
            MemoPlugin.ACTION_OPEN_SUBTASKS,
            mapOf("id" to taskId, "title" to "上海出差准备"),
        )
        assertTrue(fromEdit is PluginActionResult.Navigate)
        assertEquals("上海出差准备", loadMemos().single().title)
    }

    @Test
    fun subtasksSupportBatchAddMoveUndoDeleteRenameCancelAndAllDoneCompletionFlow() {
        save(title = "发布上线")
        val taskId = loadMemos().single().id

        // 分号隔开一次批量添加多条子任务。
        val batch = handle(
            MemoPlugin.ACTION_SAVE_SUBTASK,
            mapOf("id" to taskId, "subtaskTitle" to "跑回归测试；更新日志；打标签"),
        )
        assertTrue(batch is PluginActionResult.Refresh)
        batch as PluginActionResult.Refresh
        assertTrue(batch.message.orEmpty().contains("3 条"))
        assertTrue("subtaskTitle" in batch.clearInputIds)
        assertEquals(
            listOf("跑回归测试", "更新日志", "打标签"),
            loadMemos().single().subtasks.map { it.title },
        )

        // 上移第 2 条到第 1 位。
        val secondId = loadMemos().single().subtasks[1].id
        assertTrue(
            handle(
                MemoPlugin.ACTION_MOVE_SUBTASK,
                mapOf("id" to taskId, "subtaskId" to secondId, "direction" to "up"),
            ) is PluginActionResult.Refresh,
        )
        assertEquals(
            listOf("更新日志", "跑回归测试", "打标签"),
            loadMemos().single().subtasks.map { it.title },
        )

        // 删除子任务支持撤销并精准回到原下标。
        val deleted = handle(
            MemoPlugin.ACTION_DELETE_SUBTASK,
            mapOf("id" to taskId, "subtaskId" to secondId),
        ) as PluginActionResult.Refresh
        assertEquals("撤销", deleted.undoLabel)
        val undoAction = deleted.undoAction as PluginAction.Host
        assertEquals(MemoPlugin.ACTION_RESTORE_SUBTASK, undoAction.actionId)
        assertEquals(2, loadMemos().single().subtasks.size)
        assertTrue(handle(undoAction.actionId, undoAction.params) is PluginActionResult.Refresh)
        assertEquals(
            listOf("更新日志", "跑回归测试", "打标签"),
            loadMemos().single().subtasks.map { it.title },
        )

        // 重命名模式显示明确状态与「取消重命名」主行动按钮。
        val renameView = loadSubtasks(taskId, mapOf("subtaskId" to secondId))
        assertEquals("正在重命名", renameView.metrics.first().label)
        assertEquals("取消重命名", renameView.primaryAction?.label)
        assertEquals("正在重命名…", renameView.items.first { it.id == secondId }.subtitle)

        // 逐个勾选子任务，最后一条完成时触发「完成主任务」闭环提示与主按钮。
        val allIds = loadMemos().single().subtasks.map { it.id }
        val r1 = handle(MemoPlugin.ACTION_TOGGLE_SUBTASK, mapOf("id" to taskId, "subtaskId" to allIds[0])) as PluginActionResult.Refresh
        assertNull(r1.undoAction)
        val r2 = handle(MemoPlugin.ACTION_TOGGLE_SUBTASK, mapOf("id" to taskId, "subtaskId" to allIds[1])) as PluginActionResult.Refresh
        assertNull(r2.undoAction)
        val r3 = handle(MemoPlugin.ACTION_TOGGLE_SUBTASK, mapOf("id" to taskId, "subtaskId" to allIds[2])) as PluginActionResult.Refresh
        assertEquals("完成主任务", r3.undoLabel)
        assertEquals(
            PluginAction.Host(MemoPlugin.ACTION_COMPLETE, mapOf("id" to taskId)),
            r3.undoAction,
        )

        val allDoneView = loadSubtasks(taskId)
        assertEquals("子任务已全完成 · 标记主任务完成", allDoneView.primaryAction?.label)

        // 从子任务页直接回编辑页，保留任务数据。
        val backToEdit = handle(MemoPlugin.ACTION_OPEN_EDIT_FROM_SUBTASKS, mapOf("id" to taskId))
        assertTrue(backToEdit is PluginActionResult.Navigate)
        backToEdit as PluginActionResult.Navigate
        assertEquals("edit", backToEdit.pageId)
        assertEquals("发布上线", backToEdit.params["title"])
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

    private fun loadSubtasks(
        taskId: String,
        extraParams: Map<String, String> = emptyMap(),
    ): PluginDataResult =
        MemoPlugin.dataHandlers
            .getValue(dataSourceKey(MemoPlugin.PLUGIN_ID, MemoPlugin.SOURCE_SUBTASKS))
            .load(
                PluginPageDataContext(
                    request = PluginPageDataRequest(
                        pluginId = MemoPlugin.PLUGIN_ID,
                        pageId = "subtasks",
                        sourceId = MemoPlugin.SOURCE_SUBTASKS,
                        params = mapOf("id" to taskId) + extraParams,
                    ),
                    storage = storage,
                ),
            )
}
