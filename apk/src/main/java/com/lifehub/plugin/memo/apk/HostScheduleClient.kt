package com.lifehub.plugin.memo.apk

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import com.lifehub.pluginapi.PluginHostProtocol

/**
 * 通知宿主重新排程定时提醒。
 *
 * 宿主 authority 带构建后缀（debug 为 `.debug`），因此按 action 查询而不是写死；
 * 失败时静默忽略：宿主会在下次启动、开机或到点时自行校正。
 */
internal object HostScheduleClient {

    fun requestSync(context: Context) {
        val authority = resolveAuthority(context) ?: return
        runCatching {
            context.contentResolver.call(
                Uri.parse("content://$authority"),
                PluginHostProtocol.METHOD_SCHEDULE_SYNC,
                null,
                null,
            )
        }
    }

    private fun resolveAuthority(context: Context): String? {
        val intent = Intent(PluginHostProtocol.ACTION_PROVIDER)
        @Suppress("DEPRECATION")
        val providers = context.packageManager
            .queryIntentContentProviders(intent, PackageManager.MATCH_ALL)
        return providers.firstOrNull()?.providerInfo?.authority
    }
}
