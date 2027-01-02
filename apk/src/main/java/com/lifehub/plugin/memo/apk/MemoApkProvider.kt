package com.lifehub.plugin.memo.apk

import android.content.Context
import com.lifehub.app.plugin.runtime.PluginModule
import com.lifehub.app.plugins.MemoPlugin
import com.lifehub.plugin.apkkit.BasePluginApkProvider
import com.lifehub.plugin.apkkit.HostProviderClient
import com.lifehub.pluginapi.PluginActionRequest
import com.lifehub.pluginapi.PluginActionResult
import com.lifehub.pluginapi.PluginAiToolCallRequest
import com.lifehub.pluginapi.PluginAiToolCallResponse
import com.lifehub.pluginapi.PluginSchedule
import com.lifehub.pluginapi.PluginScheduledTaskResult

/**
 * 任务清单 APK 插件的 Binder 入口（基于 SDK [BasePluginApkProvider] 统一壳层）。
 */
class MemoApkProvider : BasePluginApkProvider<MemoApkStorage>() {

    override val pluginModule: PluginModule = MemoPlugin

    override val isDebugBuild: Boolean = BuildConfig.DEBUG

    override fun createStorage(appContext: Context): MemoApkStorage = MemoApkStorage(
        context = appContext,
        onImported = { HostProviderClient.requestScheduleSync(appContext, lastCallerPackage) },
    )

    override fun onAfterAction(
        request: PluginActionRequest,
        result: PluginActionResult,
        callerPackage: String?,
    ) {
        if (request.actionId in MemoPlugin.SCHEDULE_SYNC_ACTION_IDS &&
            (result is PluginActionResult.Refresh || result is PluginActionResult.Navigate)
        ) {
            HostProviderClient.requestScheduleSync(requireNotNull(context), callerPackage)
        }
    }

    override fun onExecuteAiTool(
        request: PluginAiToolCallRequest,
        callerPackage: String?,
    ): PluginAiToolCallResponse {
        val response = MemoPlugin.executeAiTool(request, storage)
        if (request.tool == MemoPlugin.AI_TOOL_ADD_MEMO && response.ok) {
            HostProviderClient.requestScheduleSync(requireNotNull(context), callerPackage)
        }
        return response
    }

    override fun onQuerySchedule(): PluginSchedule = MemoPlugin.querySchedule(storage)

    override fun onRunScheduledTask(firedAt: Long): PluginScheduledTaskResult =
        MemoPlugin.runScheduledTask(storage, firedAt)
}
