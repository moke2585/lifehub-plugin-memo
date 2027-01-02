package com.lifehub.app.plugins

import com.lifehub.pluginapi.PluginAction
import com.lifehub.pluginapi.PluginActionContext
import com.lifehub.pluginapi.PluginActionResult
import com.lifehub.pluginapi.PluginDataAction
import com.lifehub.pluginapi.PluginDataItem
import com.lifehub.pluginapi.PluginDataResult
import com.lifehub.pluginapi.PluginDataTone
import com.lifehub.pluginapi.PluginMetric
import com.lifehub.pluginapi.PluginPageDataContext
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.put
import java.util.UUID

internal fun MemoPlugin.subtaskBaseParams(
    taskId: String,
    params: Map<String, String>,
): Map<String, String> = buildMap {
    put("id", taskId)
    params["filter"]?.takeIf { it.isNotBlank() }?.let { put("filter", normalizeFilter(it)) }
    params["sort"]?.takeIf { it.isNotBlank() }?.let { put("sort", normalizeSort(it)) }
}

internal fun MemoPlugin.loadSubtasks(context: PluginPageDataContext): PluginDataResult {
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

internal fun MemoPlugin.toSubtaskDataItem(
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
internal fun MemoPlugin.openSubtasks(context: PluginActionContext): PluginActionResult {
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

internal fun MemoPlugin.openEditFromSubtasks(context: PluginActionContext): PluginActionResult {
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

internal fun MemoPlugin.saveSubtask(context: PluginActionContext): PluginActionResult {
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

internal fun MemoPlugin.toggleSubtask(context: PluginActionContext): PluginActionResult {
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

internal fun MemoPlugin.deleteSubtask(context: PluginActionContext): PluginActionResult {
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

internal fun MemoPlugin.restoreSubtask(context: PluginActionContext): PluginActionResult {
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

internal fun MemoPlugin.moveSubtask(context: PluginActionContext): PluginActionResult {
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
