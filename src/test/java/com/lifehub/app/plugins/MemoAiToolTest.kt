package com.lifehub.app.plugins

import com.lifehub.app.plugins.testing.FakePluginStorage
import com.lifehub.pluginapi.PluginAiToolCallRequest
import com.lifehub.pluginapi.PluginAiToolErrorCodes
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoAiToolTest {

    private val storage = FakePluginStorage()
    private val json = Json { encodeDefaults = true }

    @Test
    fun searchesTitleAndBody() {
        insert(memo(id = "m1", title = "报销流程", body = "整理发票"))
        insert(memo(id = "m2", title = "购物", body = "报销单打印"))
        insert(memo(id = "m3", title = "读书"))

        val response = call("search_memos", buildJsonObject { put("query", "报销") })

        assertTrue(response.ok)
        val result = requireNotNull(response.result)
        assertEquals(2, result.data!!.jsonObject["total"]!!.jsonPrimitive.int)
        assertEquals(
            listOf("m1", "m2"),
            result.data!!.jsonObject["items"]!!.jsonArray.map {
                it.jsonObject["id"]!!.jsonPrimitive.content
            }.sorted(),
        )
        assertTrue(result.summary.contains("2"))
        assertFalse(result.truncated)
    }

    @Test
    fun returnsCompletedAndDeadlineFields() {
        val deadline = "2026-12-20"
        insert(
            memo(
                id = "m1",
                title = "交报告",
                deadline = deadline,
                completedAt = 1L,
            ),
        )

        val response = call("search_memos", buildJsonObject { put("query", "报告") })

        val item = requireNotNull(response.result).data!!.jsonObject["items"]!!.jsonArray.single().jsonObject
        assertEquals(deadline, item["deadline"]!!.jsonPrimitive.content)
        assertTrue(item["completed"]!!.jsonPrimitive.content == "true")
    }

    @Test
    fun truncatesWhenMatchesExceedLimit() {
        repeat(5) { index ->
            insert(memo(id = "m$index", title = "报销 $index"))
        }

        val response = call(
            "search_memos",
            buildJsonObject {
                put("query", "报销")
                put("limit", 2)
            },
        )

        val result = requireNotNull(response.result)
        assertTrue(result.truncated)
        assertEquals(2, result.data!!.jsonObject["items"]!!.jsonArray.size)
        assertEquals(5, result.data!!.jsonObject["total"]!!.jsonPrimitive.int)
        assertTrue(result.summary.contains("展示前 2 条"))
    }

    @Test
    fun rejectsBlankQuery() {
        val response = call("search_memos", buildJsonObject { put("query", "  ") })

        assertFalse(response.ok)
        assertEquals(PluginAiToolErrorCodes.INVALID_ARGUMENTS, response.error?.code)
    }

    @Test
    fun rejectsLimitOutOfRange() {
        val response = call(
            "search_memos",
            buildJsonObject {
                put("query", "报销")
                put("limit", 21)
            },
        )

        assertFalse(response.ok)
        assertEquals(PluginAiToolErrorCodes.INVALID_ARGUMENTS, response.error?.code)
    }

    @Test
    fun rejectsUnknownTool() {
        val response = call("delete_everything", buildJsonObject { })

        assertFalse(response.ok)
        assertEquals(PluginAiToolErrorCodes.TOOL_NOT_FOUND, response.error?.code)
    }

    @Test
    fun deniesWithoutStorage() {
        val response = MemoPlugin.executeAiTool(
            request("search_memos", buildJsonObject { put("query", "报销") }),
            storage = null,
        )

        assertFalse(response.ok)
        assertEquals(PluginAiToolErrorCodes.DENIED, response.error?.code)
    }

    @Test
    fun addMemoRequiresConfirmation() {
        val response = call(
            "add_memo",
            buildJsonObject { put("title", "买牛奶") },
            confirmed = false,
        )

        assertFalse(response.ok)
        assertEquals(PluginAiToolErrorCodes.CONFIRMATION_REQUIRED, response.error?.code)
        assertEquals(0, storage.count("memos"))
    }

    @Test
    fun addMemoInsertsAndReturnsRefreshSources() {
        val response = call(
            "add_memo",
            buildJsonObject {
                put("title", "买牛奶")
                put("body", "两盒")
                put("priority", 4)
                put("deadline", "2026-12-20")
            },
            confirmed = true,
        )

        assertTrue(response.ok)
        assertEquals(1, storage.count("memos"))
        assertTrue(response.refreshSourceIds.contains(MemoPlugin.SOURCE_ENTRIES))
        assertTrue(response.refreshSourceIds.contains(MemoPlugin.SOURCE_SUMMARY))
        val result = requireNotNull(response.result)
        assertTrue(result.summary.contains("买牛奶"))
        val data = result.data!!.jsonObject
        assertEquals("买牛奶", data["title"]!!.jsonPrimitive.content)
        assertEquals(4, data["priority"]!!.jsonPrimitive.int)
    }

    @Test
    fun addMemoIsIdempotentByRequestId() {
        val arguments = buildJsonObject { put("title", "只添加一次") }
        val first = call("add_memo", arguments, confirmed = true, requestId = "req_same")
        val second = call("add_memo", arguments, confirmed = true, requestId = "req_same")

        assertTrue(first.ok)
        assertTrue(second.ok)
        assertEquals(1, storage.count("memos"))
        assertEquals(
            first.result!!.data!!.jsonObject["id"]!!.jsonPrimitive.content,
            second.result!!.data!!.jsonObject["id"]!!.jsonPrimitive.content,
        )
    }

    @Test
    fun addMemoRejectsInvalidDeadlineAndPriority() {
        val badDate = call(
            "add_memo",
            buildJsonObject {
                put("title", "任务")
                put("deadline", "2026/12/20")
            },
            confirmed = true,
        )
        assertEquals(PluginAiToolErrorCodes.INVALID_ARGUMENTS, badDate.error?.code)

        val badPriority = call(
            "add_memo",
            buildJsonObject {
                put("title", "任务")
                put("priority", 9)
            },
            confirmed = true,
        )
        assertEquals(PluginAiToolErrorCodes.INVALID_ARGUMENTS, badPriority.error?.code)
    }

    private fun call(
        tool: String,
        arguments: kotlinx.serialization.json.JsonObject,
        confirmed: Boolean = false,
        requestId: String = "req_memo",
    ) = MemoPlugin.executeAiTool(
        request(tool, arguments, confirmed = confirmed, requestId = requestId),
        storage,
    )

    private fun request(
        tool: String,
        arguments: kotlinx.serialization.json.JsonObject,
        confirmed: Boolean = false,
        requestId: String = "req_memo",
    ) = PluginAiToolCallRequest(
        pluginId = MemoPlugin.PLUGIN_ID,
        tool = tool,
        arguments = arguments,
        requestId = requestId,
        confirmed = confirmed,
    )

    private fun insert(memo: MemoEntry) {
        storage.insert("memos", json.encodeToString(memo), memo.id)
    }

    private fun memo(
        id: String,
        title: String,
        body: String = "",
        deadline: String? = null,
        completedAt: Long? = null,
        updatedAt: Long = 0L,
    ): MemoEntry = MemoEntry(
        id = id,
        title = title,
        body = body,
        deadline = deadline,
        completedAt = completedAt,
        createdAt = 0L,
        updatedAt = updatedAt,
    )
}
