package com.lifehub.plugin.memo.apk

import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Process
import com.lifehub.app.plugins.MemoPlugin
import com.lifehub.pluginapi.PluginActionContext
import com.lifehub.pluginapi.PluginActionRequest
import com.lifehub.pluginapi.PluginActionResult
import com.lifehub.pluginapi.PluginAiToolCallRequest
import com.lifehub.pluginapi.PluginAiToolCallResponse
import com.lifehub.pluginapi.PluginAiToolErrorCodes
import com.lifehub.pluginapi.PluginAiToolErrorPayload
import com.lifehub.pluginapi.PluginAiToolsFileParser
import com.lifehub.pluginapi.PluginApkProtocol
import com.lifehub.pluginapi.PluginPageDataContext
import com.lifehub.pluginapi.PluginPageDataRequest
import com.lifehub.pluginapi.PluginPathRules
import com.lifehub.pluginapi.PluginScheduledTaskRequest
import com.lifehub.pluginapi.PluginToolSchemaValidator
import java.security.MessageDigest
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject

/**
 * 任务清单 APK 插件的 Binder 入口。
 *
 * 宿主只通过 JSON 调用 provider；页面仍由宿主渲染，插件不包含 Compose。
 */
class MemoApkProvider : ContentProvider() {

    private lateinit var storage: MemoApkStorage
    private val json = PluginApkProtocol.json

    /** 测试用：覆盖调用方环境；为 null 时读取真实 Binder 与包管理器信息。 */
    internal var callerEnvironment: CallerEnvironment? = null

    override fun onCreate(): Boolean {
        storage = MemoApkStorage(requireNotNull(context))
        return true
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val callerPackage = callerEnvironment?.callingPackage ?: callingPackage
        if (!isTrustedCaller()) {
            return errorBundle("未授权的调用方")
        }
        return try {
            when (method) {
                PluginApkProtocol.METHOD_VERSION -> Bundle().apply {
                    // 任务清单仍使用协议 v1；不支持分片，保持与旧宿主兼容。
                    putInt(PluginApkProtocol.KEY_VERSION, 1)
                }

                PluginApkProtocol.METHOD_MANIFEST -> jsonBundle(readAsset(MANIFEST_FILE))

                PluginApkProtocol.METHOD_PAGE -> {
                    val path = arg ?: return errorBundle("缺少页面路径")
                    if (!PluginPathRules.isSafeRelativePath(path)) {
                        return errorBundle("页面路径不安全：$path")
                    }
                    jsonBundle(readAsset(path))
                }

                PluginApkProtocol.METHOD_ACTION -> {
                    val request = json.decodeFromString<PluginActionRequest>(
                        arg ?: return errorBundle("缺少 action 请求"),
                    )
                    if (request.pluginId != MemoPlugin.PLUGIN_ID) {
                        return errorBundle("插件 ID 不匹配：${request.pluginId}")
                    }
                    val handler = MemoPlugin.actionHandlers[request.actionId]
                        ?: return errorBundle("未注册的插件动作：${request.actionId}")
                    val result = handler.handle(
                        PluginActionContext(
                            request = request,
                            storage = storage,
                            assetReader = { path ->
                                runCatching { readAsset(path) }.getOrNull()
                            },
                        ),
                    )
                    // 提醒设置、任务保存/完成等变更后通知宿主重新排程；宿主只异步查询，不会回调本 provider。
                    if (request.actionId in MemoPlugin.SCHEDULE_SYNC_ACTION_IDS &&
                        (result is PluginActionResult.Refresh || result is PluginActionResult.Navigate)
                    ) {
                        HostScheduleClient.requestSync(requireNotNull(context), callerPackage)
                    }
                    jsonBundle(json.encodeToString(result))
                }

                PluginApkProtocol.METHOD_DATA -> {
                    val request = json.decodeFromString<PluginPageDataRequest>(
                        arg ?: return errorBundle("缺少数据请求"),
                    )
                    if (request.pluginId != MemoPlugin.PLUGIN_ID) {
                        return errorBundle("插件 ID 不匹配：${request.pluginId}")
                    }
                    val handler = MemoPlugin.dataHandlers["${request.pluginId}/${request.sourceId}"]
                        ?: return errorBundle("未注册的数据源：${request.sourceId}")
                    val result = handler.load(
                        PluginPageDataContext(
                            request = request,
                            storage = storage,
                            assetReader = { path ->
                                runCatching { readAsset(path) }.getOrNull()
                            },
                        ),
                    )
                    jsonBundle(json.encodeToString(result))
                }

                PluginApkProtocol.METHOD_AI_TOOL -> {
                    val request = json.decodeFromString<PluginAiToolCallRequest>(
                        arg ?: return errorBundle("缺少 AI 工具请求"),
                    )
                    if (request.pluginId != MemoPlugin.PLUGIN_ID) {
                        return errorBundle("插件 ID 不匹配：${request.pluginId}")
                    }
                    if (request.protocol != AI_TOOL_PROTOCOL) {
                        return aiToolErrorBundle(
                            PluginAiToolErrorCodes.INVALID_ARGUMENTS,
                            "不支持的 AI 工具协议版本：${request.protocol}",
                        )
                    }
                    if (!REQUEST_ID_PATTERN.matches(request.requestId)) {
                        return aiToolErrorBundle(
                            PluginAiToolErrorCodes.INVALID_ARGUMENTS,
                            "requestId 不合法",
                        )
                    }
                    val schema = aiToolSchema(request.tool)
                        ?: return aiToolErrorBundle(
                            PluginAiToolErrorCodes.TOOL_NOT_FOUND,
                            "未声明的 AI 工具：${request.tool}",
                        )
                    val issues = PluginToolSchemaValidator.validateArguments(
                        schema,
                        request.arguments.toString(),
                    )
                    if (issues.isNotEmpty()) {
                        return aiToolErrorBundle(
                            PluginAiToolErrorCodes.INVALID_ARGUMENTS,
                            issues.take(3).joinToString("；") { "${it.path}: ${it.message}" },
                        )
                    }
                    jsonBundle(json.encodeToString(MemoPlugin.executeAiTool(request, storage)))
                }

                PluginApkProtocol.METHOD_EXPORT_BACKUP -> jsonBundle(storage.exportSnapshot())
                PluginApkProtocol.METHOD_IMPORT_BACKUP -> {
                    val count = storage.importSnapshot(
                        arg ?: return errorBundle("缺少备份数据"),
                    )
                    Bundle().apply {
                        putBoolean(PluginApkProtocol.KEY_OK, true)
                        putInt(KEY_RECORD_COUNT, count)
                    }
                }

                PluginApkProtocol.METHOD_SCHEDULE -> jsonBundle(
                    json.encodeToString(MemoPlugin.querySchedule(storage)),
                )

                PluginApkProtocol.METHOD_SCHEDULED_TASK -> {
                    val request = json.decodeFromString<PluginScheduledTaskRequest>(
                        arg ?: return errorBundle("缺少定时任务请求"),
                    )
                    jsonBundle(
                        json.encodeToString(MemoPlugin.runScheduledTask(storage, request.firedAt)),
                    )
                }

                else -> errorBundle("未知 provider 方法：$method")
            }
        } catch (error: Exception) {
            errorBundle(error.message ?: "插件执行失败")
        }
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

    private fun readAsset(path: String): String {
        require(PluginPathRules.isSafeRelativePath(path)) { "插件资产路径不安全：$path" }
        return requireNotNull(context).assets
            .open("plugins/${MemoPlugin.PLUGIN_ID}/$path")
            .bufferedReader()
            .use { it.readText() }
    }

    /** 从 ai_tools.json 读取已发布 schema，保证插件侧校验与宿主一致。 */
    private fun aiToolSchema(tool: String): String? {
        val raw = runCatching { readAsset(AI_TOOLS_FILE) }.getOrNull() ?: return null
        val document = PluginAiToolsFileParser.parse(raw).getOrNull() ?: return null
        return document.tools
            .firstOrNull { it.name == tool }
            ?.inputSchema
            ?.takeIf { it is JsonObject }
            ?.toString()
    }

    private fun aiToolErrorBundle(code: String, message: String): Bundle = jsonBundle(
        json.encodeToString(
            PluginAiToolCallResponse(
                ok = false,
                error = PluginAiToolErrorPayload(code = code, message = message),
            ),
        ),
    )

    private fun jsonBundle(value: String): Bundle {
        val bytes = value.toByteArray(Charsets.UTF_8).size
        if (bytes > PluginApkProtocol.MAX_PAYLOAD_BYTES) {
            return errorBundle("响应 $bytes 字节超过 Binder 负载上限")
        }
        return Bundle().apply {
            putBoolean(PluginApkProtocol.KEY_OK, true)
            putString(PluginApkProtocol.KEY_JSON, value)
        }
    }

    private fun errorBundle(message: String): Bundle = Bundle().apply {
        putBoolean(PluginApkProtocol.KEY_OK, false)
        putString(PluginApkProtocol.KEY_ERROR, message)
    }

    private fun isTrustedCaller(): Boolean {
        val override = callerEnvironment
        if (override != null) {
            return CallerTrust.isTrusted(
                callerPackage = override.callingPackage,
                callingUid = override.callingUid,
                myUid = override.myUid,
                selfPackage = override.selfPackage,
                isDebugBuild = override.isDebugBuild,
                signatureOf = override::signatureSha256,
            )
        }
        return CallerTrust.isTrusted(
            callerPackage = callingPackage,
            callingUid = Binder.getCallingUid(),
            myUid = Process.myUid(),
            selfPackage = requireNotNull(context).packageName,
            isDebugBuild = BuildConfig.DEBUG,
            signatureOf = ::signatureSha256,
        )
    }

    /** 调用方 APK 签名证书的 SHA-256 指纹；读不到时返回 null（按不可信处理）。 */
    private fun signatureSha256(packageName: String): String? {
        val packageManager = context?.packageManager ?: return null
        val certificate = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val info = packageManager.getPackageInfo(
                    packageName,
                    PackageManager.GET_SIGNING_CERTIFICATES,
                )
                info.signingInfo?.apkContentsSigners?.firstOrNull()
                    ?: info.signingInfo?.signingCertificateHistory?.firstOrNull()
            } else {
                @Suppress("DEPRECATION")
                packageManager.getPackageInfo(packageName, PackageManager.GET_SIGNATURES)
                    .signatures
                    ?.firstOrNull()
            }
        }.getOrNull() ?: return null
        return runCatching {
            MessageDigest.getInstance("SHA-256")
                .digest(certificate.toByteArray())
                .joinToString(separator = "") { byte -> "%02x".format(byte) }
        }.getOrNull()
    }

    private companion object {
        const val MANIFEST_FILE = "manifest.json"
        const val AI_TOOLS_FILE = "ai_tools.json"
        const val AI_TOOL_PROTOCOL = 1
        const val KEY_RECORD_COUNT = "recordCount"
        val REQUEST_ID_PATTERN = Regex("^[A-Za-z0-9_-]{1,64}$")
    }
}
