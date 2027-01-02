package com.lifehub.plugin.memo.apk

import android.content.Context
import com.lifehub.app.plugins.MemoPlugin
import com.lifehub.plugin.apkkit.BasePluginApkStorage
import com.lifehub.pluginapi.PluginDataSnapshot

/** 任务清单 APK 插件私有 SQLite 存储（复用 SDK [BasePluginApkStorage]，内置 WAL 与快照缓存）。 */
class MemoApkStorage(
    context: Context,
    private val onImported: () -> Unit = {},
) : BasePluginApkStorage(
    context = context,
    databaseName = DATABASE_NAME,
    pluginId = MemoPlugin.PLUGIN_ID,
    dataSchemaVersion = DATA_SCHEMA_VERSION,
) {
    override fun onAfterImport(snapshot: PluginDataSnapshot, recordCount: Int) {
        onImported()
    }

    companion object {
        const val DATA_SCHEMA_VERSION: Int = 1
        private const val DATABASE_NAME = "lifehub_memo_plugin.db"
    }
}
