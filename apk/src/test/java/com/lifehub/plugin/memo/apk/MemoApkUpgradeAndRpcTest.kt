package com.lifehub.plugin.memo.apk

import android.content.ComponentName
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.IntentFilter
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.net.Uri
import android.os.Bundle
import androidx.test.core.app.ApplicationProvider
import com.lifehub.app.plugins.MemoPlugin
import com.lifehub.pluginapi.PluginActionRequest
import com.lifehub.pluginapi.PluginActionResult
import com.lifehub.pluginapi.PluginAiToolCallRequest
import com.lifehub.pluginapi.PluginAiToolCallResponse
import com.lifehub.pluginapi.PluginAiToolErrorCodes
import com.lifehub.pluginapi.PluginApkProtocol
import com.lifehub.pluginapi.PluginDataResult
import com.lifehub.pluginapi.PluginHostProtocol
import com.lifehub.pluginapi.PluginPageDataRequest
import com.lifehub.pluginapi.PluginSchedule
import com.lifehub.pluginapi.PluginScheduledTaskRequest
import com.lifehub.pluginapi.PluginScheduledTaskResult
import java.time.LocalDate
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/**
 * P2-3 任务清单插件升级兼容性与 Provider RPC 全链路回归测试：
 * 1. 模拟已上架 v1.4.1 旧版非 WAL SQLite 数据库原位升级到 [MemoApkStorage]，校验 0 数据丢失与索引完整；
 * 2. 校验 [MemoApkProvider] 全量 RPC（manifest/page/action/data/AI 工具排程同步/备份恢复排程同步/定时任务）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MemoApkUpgradeAndRpcTest {

    private lateinit var context: Context
    private val json = PluginApkProtocol.json

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase(DATABASE_NAME)
        FakeHostProvider.reset()
        registerFakeHostProvider()
    }

    @After
    fun tearDown() {
        context.deleteDatabase(DATABASE_NAME)
        FakeHostProvider.reset()
    }

    @Test
    fun upgradesFromLegacyNonWalV1DatabaseAndPreservesRecordsAndIndexes() {
        val legacyHelper = LegacyV1MemoOpenHelper(context)
        legacyHelper.writableDatabase.let { db ->
            insertLegacyRow(
                db = db,
                collection = "memos",
                id = "m_legacy_1",
                payload = """{"id":"m_legacy_1","title":"提交季度总结","priority":5,"deadline":"2027-01-10","createdAt":1700000000000,"updatedAt":1700000005000}""",
                createdAt = 1_700_000_000_000L,
                updatedAt = 1_700_000_005_000L,
            )
            insertLegacyRow(
                db = db,
                collection = "memo_settings",
                id = "default",
                payload = """{"enabled":true,"hour":9,"minute":30}""",
                createdAt = 1_700_000_006_000L,
                updatedAt = 1_700_000_006_000L,
            )
            assertEquals(1, db.version)
        }
        legacyHelper.close()

        val upgraded = MemoApkStorage(context)
        assertEquals(listOf("memo_settings", "memos"), upgraded.collections())
        val memoRecord = upgraded.get("memos", "m_legacy_1")
        assertNotNull(memoRecord)
        assertEquals(1_700_000_000_000L, memoRecord!!.createdAt)
        assertEquals(1_700_000_005_000L, memoRecord.updatedAt)
        assertTrue(memoRecord.payload.contains("提交季度总结"))

        // 事务回滚应正确失效缓存，保持旧数据不变
        assertThrows(IllegalStateException::class.java) {
            upgraded.transaction {
                upgraded.insert("memos", """{"id":"m_rollback","title":"temp","createdAt":1,"updatedAt":1}""", "m_rollback")
                error("rollback")
            }
        }
        assertEquals(1, upgraded.count("memos"))

        val exported = upgraded.exportSnapshot()
        assertTrue(exported.contains("\"dataSchemaVersion\":1"))
        upgraded.clear()
        assertEquals(0, upgraded.count("memos"))
        assertEquals(2, upgraded.importSnapshot(exported))
        assertEquals(1, upgraded.count("memos"))

        SQLiteDatabase.openDatabase(
            context.getDatabasePath(DATABASE_NAME).absolutePath,
            null,
            SQLiteDatabase.OPEN_READONLY,
        ).use { rawDb ->
            assertEquals(1, rawDb.version)
            rawDb.rawQuery(
                "SELECT name FROM sqlite_master WHERE type='index' AND name='idx_records_collection_updated'",
                null,
            ).use { cursor ->
                assertTrue("升级后索引必须保持完整", cursor.moveToFirst())
            }
        }
    }

    @Test
    fun providerFullRpcAndScheduleSyncOnActionsAiToolsAndBackupImport() {
        val provider = createTrustedProvider()
        val futureDate = LocalDate.now().plusDays(3).toString()

        assertEquals(
            1,
            provider.call(PluginApkProtocol.METHOD_VERSION, null, null)
                .getInt(PluginApkProtocol.KEY_VERSION),
        )
        val manifestBundle = provider.call(PluginApkProtocol.METHOD_MANIFEST, null, null)
        assertTrue(manifestBundle.getBoolean(PluginApkProtocol.KEY_OK))
        assertTrue(manifestBundle.getString(PluginApkProtocol.KEY_JSON).orEmpty().contains(MemoPlugin.PLUGIN_ID))

        val validPage = provider.call(PluginApkProtocol.METHOD_PAGE, "pages/list.json", null)
        assertTrue(validPage.getBoolean(PluginApkProtocol.KEY_OK))
        val unsafePage = provider.call(PluginApkProtocol.METHOD_PAGE, "../manifest.json", null)
        assertFalse(unsafePage.getBoolean(PluginApkProtocol.KEY_OK))

        // 开启默认截止当天提醒 + 每日提醒，每次成功动作都会通知宿主重新排程
        callAction(
            provider,
            MemoPlugin.ACTION_SET_DEFAULT_TASK_REMIND,
            mapOf("defaultTaskRemind" to "same_day"),
        )
        val syncBeforeEnable = FakeHostProvider.scheduleSyncCount
        callAction(
            provider,
            MemoPlugin.ACTION_SET_REMINDER_ENABLED,
            mapOf("remindEnabled" to "true"),
        )
        assertEquals(syncBeforeEnable + 1, FakeHostProvider.scheduleSyncCount)

        // 失败动作不应触发排程同步
        val syncBeforeFail = FakeHostProvider.scheduleSyncCount
        val failedSave = callAction(provider, MemoPlugin.ACTION_SAVE, mapOf("title" to "   "))
        assertTrue(failedSave is PluginActionResult.Failure)
        assertEquals(syncBeforeFail, FakeHostProvider.scheduleSyncCount)

        // AI 工具添加带截止日期任务：未确认不触发排程同步；确认写入成功后必须触发宿主排程同步！
        val syncBeforeAi = FakeHostProvider.scheduleSyncCount
        val unconfirmed = callAddMemoAiTool(provider, confirmed = false, deadline = futureDate)
        assertFalse(unconfirmed.ok)
        assertEquals(PluginAiToolErrorCodes.CONFIRMATION_REQUIRED, unconfirmed.error?.code)
        assertEquals(syncBeforeAi, FakeHostProvider.scheduleSyncCount)

        val confirmed = callAddMemoAiTool(provider, confirmed = true, deadline = futureDate)
        assertTrue(confirmed.ok)
        assertEquals(syncBeforeAi + 1, FakeHostProvider.scheduleSyncCount)

        // 查询数据源与定时排程
        val entriesData = callData(provider, MemoPlugin.SOURCE_ENTRIES, emptyMap())
        assertEquals(1, entriesData.items.size)
        assertEquals("续签护照", entriesData.items.single().title)

        val scheduleBundle = provider.call(PluginApkProtocol.METHOD_SCHEDULE, null, null)
        val schedule = json.decodeFromString<PluginSchedule>(
            scheduleBundle.getString(PluginApkProtocol.KEY_JSON)!!,
        )
        assertTrue(schedule.enabled)
        assertTrue(schedule.nextRunAt > 0L)

        val taskBundle = provider.call(
            PluginApkProtocol.METHOD_SCHEDULED_TASK,
            json.encodeToString(PluginScheduledTaskRequest(firedAt = System.currentTimeMillis())),
            null,
        )
        val taskResult = json.decodeFromString<PluginScheduledTaskResult>(
            taskBundle.getString(PluginApkProtocol.KEY_JSON)!!,
        )
        assertTrue(taskResult.nextRunAt > 0L)

        // 备份导出与导入（导入后自动触发宿主排程同步）
        val exported = provider.call(PluginApkProtocol.METHOD_EXPORT_BACKUP, null, null)
            .getString(PluginApkProtocol.KEY_JSON)!!
        val syncBeforeImport = FakeHostProvider.scheduleSyncCount
        val imported = provider.call(PluginApkProtocol.METHOD_IMPORT_BACKUP, exported, null)
        assertTrue(imported.getBoolean(PluginApkProtocol.KEY_OK))
        assertTrue(imported.getInt("recordCount") > 0)
        assertEquals(syncBeforeImport + 1, FakeHostProvider.scheduleSyncCount)
    }

    private fun callAction(
        provider: MemoApkProvider,
        actionId: String,
        params: Map<String, String>,
    ): PluginActionResult {
        val req = PluginActionRequest(
            pluginId = MemoPlugin.PLUGIN_ID,
            pageId = "list",
            actionId = actionId,
            params = params,
        )
        val bundle = provider.call(PluginApkProtocol.METHOD_ACTION, json.encodeToString(req), null)
        assertTrue(bundle.getString(PluginApkProtocol.KEY_ERROR), bundle.getBoolean(PluginApkProtocol.KEY_OK))
        return json.decodeFromString(bundle.getString(PluginApkProtocol.KEY_JSON)!!)
    }

    private fun callData(
        provider: MemoApkProvider,
        sourceId: String,
        params: Map<String, String>,
    ): PluginDataResult {
        val req = PluginPageDataRequest(
            pluginId = MemoPlugin.PLUGIN_ID,
            pageId = "list",
            sourceId = sourceId,
            params = params,
        )
        val bundle = provider.call(PluginApkProtocol.METHOD_DATA, json.encodeToString(req), null)
        assertTrue(bundle.getString(PluginApkProtocol.KEY_ERROR), bundle.getBoolean(PluginApkProtocol.KEY_OK))
        return json.decodeFromString(bundle.getString(PluginApkProtocol.KEY_JSON)!!)
    }

    private fun callAddMemoAiTool(
        provider: MemoApkProvider,
        confirmed: Boolean,
        deadline: String,
    ): PluginAiToolCallResponse {
        val req = PluginAiToolCallRequest(
            pluginId = MemoPlugin.PLUGIN_ID,
            tool = MemoPlugin.AI_TOOL_ADD_MEMO,
            arguments = buildJsonObject {
                put("title", JsonPrimitive("续签护照"))
                put("priority", JsonPrimitive(4))
                put("deadline", JsonPrimitive(deadline))
            },
            confirmed = confirmed,
            requestId = "req_memo_1",
        )
        val bundle = provider.call(PluginApkProtocol.METHOD_AI_TOOL, json.encodeToString(req), null)
        assertTrue(bundle.getString(PluginApkProtocol.KEY_ERROR), bundle.getBoolean(PluginApkProtocol.KEY_OK))
        return json.decodeFromString(bundle.getString(PluginApkProtocol.KEY_JSON)!!)
    }

    private fun createTrustedProvider(): MemoApkProvider =
        Robolectric.buildContentProvider(MemoApkProvider::class.java).create().get().apply {
            callerEnvironment = object : CallerEnvironment {
                override val callingPackage: String = CallerTrust.HOST_PACKAGE
                override val callingUid: Int = 10_000
                override val myUid: Int = 10_001
                override val selfPackage: String = SELF_PACKAGE
                override val isDebugBuild: Boolean = false
                override fun signatureSha256(packageName: String): String = "release-cert"
            }
        }

    private fun registerFakeHostProvider() {
        val shadowPm = Shadows.shadowOf(context.packageManager)
        val info = ProviderInfo().apply {
            packageName = CallerTrust.HOST_PACKAGE
            name = FakeHostProvider::class.java.name
            authority = HOST_AUTHORITY
            exported = true
        }
        shadowPm.addOrUpdateProvider(info)
        shadowPm.addIntentFilterForProvider(
            ComponentName(CallerTrust.HOST_PACKAGE, FakeHostProvider::class.java.name),
            IntentFilter(PluginHostProtocol.ACTION_PROVIDER),
        )
        Robolectric.buildContentProvider(FakeHostProvider::class.java).create(info)
    }

    private fun insertLegacyRow(
        db: SQLiteDatabase,
        collection: String,
        id: String,
        payload: String,
        createdAt: Long,
        updatedAt: Long,
    ) {
        val values = ContentValues().apply {
            put("collection", collection)
            put("id", id)
            put("payload", payload)
            put("created_at", createdAt)
            put("updated_at", updatedAt)
        }
        db.insertOrThrow("records", null, values)
    }

    /** 精确复刻 v1.4.1 旧版非 WAL MemoApkStorage.Helper 的建表逻辑。 */
    private class LegacyV1MemoOpenHelper(context: Context) :
        SQLiteOpenHelper(context, DATABASE_NAME, null, 1) {

        init {
            setWriteAheadLoggingEnabled(false)
        }

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE records (
                    collection TEXT NOT NULL,
                    id TEXT NOT NULL,
                    payload TEXT NOT NULL,
                    created_at INTEGER NOT NULL,
                    updated_at INTEGER NOT NULL,
                    PRIMARY KEY (collection, id)
                )
                """.trimIndent(),
            )
            db.execSQL(
                "CREATE INDEX idx_records_collection_updated " +
                    "ON records (collection, updated_at DESC)",
            )
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
    }

    class FakeHostProvider : ContentProvider() {
        override fun onCreate(): Boolean = true

        override fun call(method: String, arg: String?, extras: Bundle?): Bundle =
            when (method) {
                PluginHostProtocol.METHOD_SCHEDULE_SYNC -> {
                    scheduleSyncCount += 1
                    Bundle().apply { putBoolean(PluginHostProtocol.KEY_OK, true) }
                }

                else -> Bundle().apply { putBoolean(PluginHostProtocol.KEY_OK, false) }
            }

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor? = null

        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
        override fun update(
            uri: Uri,
            values: ContentValues?,
            selection: String?,
            selectionArgs: Array<out String>?,
        ): Int = 0

        companion object {
            var scheduleSyncCount: Int = 0

            fun reset() {
                scheduleSyncCount = 0
            }
        }
    }

    private companion object {
        const val DATABASE_NAME = "lifehub_memo_plugin.db"
        const val SELF_PACKAGE = "com.lifehub.plugin.memo"
        const val HOST_AUTHORITY = "com.lifehub.app.host.test"
    }
}
