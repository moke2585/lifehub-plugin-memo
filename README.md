# 任务清单插件（LifeHub）

[LifeHub](https://github.com/moke2585/lifehub) 的第一方任务清单插件，以独立 headless APK 分发。宿主负责页面渲染与能力授权，插件通过 `ContentProvider` 提供 manifest、页面、action、动态数据与备份。

| 项 | 值 |
|---|---|
| 插件 ID | `com.lifehub.plugin.memo` |
| APK 包名 | `com.lifehub.plugin.memo` |
| Provider authority | `com.lifehub.plugin.memo.provider` |
| 版本 | 1.2.2（versionCode 5） |
| 插件 SDK | 1（`minHostVersion=1`） |
| 数据 schema | 1 |
| 页面 | 4 |
| 能力 | `ui.action`、`storage.private` |
| APK 协议 | v1（内联响应，不使用分片） |

## 功能

- 任务：标题、正文、截止日期（年月日滚轮）、1–5 级优先级、40 个 Emoji 图标、置顶。
- 紧急指数与排序：按优先级与剩余时间计算，支持紧急/最近排序与置顶分组。
- 列表分组：按 置顶 / 已逾期 / 今天 / 本周 / 以后 / 日常 / 已完成 分组，右侧显示相对时间（逾期 N 天、今天、明天、N 天后）；绝对日期在副标题。
- 完成与回收站：滑动完成/删除、撤销、30 天回收站、恢复与永久删除。
- 日常任务倍率：点击 emoji 独立累加当日倍数。
- 快速添加：解析“明天 18:00 交报告 p5”式输入，支持 今天/明天/后天/大后天、N天后、周X/下周X、周末、月底、YYYY-MM-DD、M月D日、M-D 与 p1–p5；时间文本保留在标题中，「日常」前缀强制为日常任务；未写日期时按当前筛选给默认值（今天、7 天内视图默认今天截止）；添加后回显解析结果并支持撤销。
- 搜索与筛选：全部/今天/7 天内/已逾期/日常 与 紧急程度/最近（同一行两个下拉选择器），独立搜索页。
- 宿主集成：主页小组件“今日任务”、全局搜索数据源 `memo_search`。

## 页面

| 页面 ID | 标题 |
|---|---|
| `list` | 任务清单 |
| `edit` | 任务编辑 |
| `trash` | 回收站 |
| `search` | 搜索任务 |

## 数据与备份

旧版内置形态的数据保存在宿主 `PluginStorage`，首次安装 APK 时迁移以下集合：

| 集合 | 内容 |
|---|---|
| `memos` | 任务 |
| `memos_trash` | 回收站（30 天） |

当前 APK 形态使用插件自己的 SQLite，数据库不暴露给宿主；宿主备份通过 provider 的 `exportBackup` / `importBackup` 读写 `PluginDataSnapshot`。迁移成功后旧数据库保留；卸载 APK 会删除插件数据库，重新安装后可从宿主旧库再次迁移。

## 仓库结构

```text
lifehub-plugin-memo/
├── build.gradle.kts                 # :plugins:memo，插件共享库
├── src/main/java/com/lifehub/app/plugins/MemoPlugin.kt
├── src/main/assets/plugins/com.lifehub.plugin.memo/
│   ├── manifest.json
│   ├── ai_tools.json
│   ├── pages-v2/*.json               # v2 源文件（唯一手写来源）
│   └── pages/*.json                  # 由宿主 tools/generate_v1_pages.py 生成
├── src/test/java/com/lifehub/app/plugins/
│   ├── MemoPluginTest.kt
│   └── MemoAiToolTest.kt
└── apk/                             # :plugins:memo-apk，headless APK
    ├── build.gradle.kts
    └── src/main/
        ├── AndroidManifest.xml
        └── java/com/lifehub/plugin/memo/apk/
            ├── MemoApkProvider.kt
            └── MemoApkStorage.kt
```

宿主不再内置任务清单；`:plugins:memo` 作为共享库被 APK 引用，manifest、页面与资产随 APK 打包，由 provider 读取并返回给宿主。

## 构建与测试

本仓库不能单独构建：`plugin-api`、`plugin-runtime` 与宿主构建脚本位于同级宿主仓库。请把本仓库与 `lifehub` 放在同一父目录。

```powershell
cd ..\lifehub

# 插件单元测试（42 项：MemoPluginTest 31 + MemoAiToolTest 11）
.\gradlew.bat :plugins:memo:testDebugUnitTest

# 插件包校验
.\gradlew.bat :dev-harness:validatePlugins

# 调试 APK
.\gradlew.bat :plugins:memo-apk:assembleDebug

# 签名的发布 APK（需要 lifehub.release.* 或 LIFEHUB_RELEASE_* 签名配置）
.\gradlew.bat :plugins:memo-apk:assembleRelease
```

产物：

- Debug：`apk/build/outputs/apk/debug/memo-apk-debug.apk`
- Release：`apk/build/outputs/apk/release/memo-apk-release.apk`

## 安装与迁移

```powershell
adb install -r lifehub-plugin-memo\apk\build\outputs\apk\debug\memo-apk-debug.apk
```

- 宿主不再内置任务清单，也没有任务清单自动迁移器；旧内置任务数据通过**旧备份导入**迁移：在旧版宿主导出备份，安装 APK 后在新宿主导入，宿主的 `PluginBackupManager` 会把 `collections` 转换为 `PluginDataSnapshot` 交给 provider。
- 卸载 APK 后宿主不再保留入口；重新安装后从备份恢复。
- Debug 与 Release 使用不同签名，切换时需先卸载旧包。

## 发布

推送 `v*` 标签（或手动触发）运行 [.github/workflows/release.yml](.github/workflows/release.yml)：

1. 检出宿主 `main` 与 ledger/travel 到同级构建目录（宿主 `settings.gradle.kts` 引入新插件仓库后，需要同步在这里检出对应仓库）；
2. 校验标签、`apk/build.gradle.kts` 的 `versionName` 与 manifest 的 `version` 一致；
3. 使用与宿主相同的签名配置构建 `:plugins:memo-apk:assembleRelease`；
4. 用 `apksigner` 验签，生成 `plugin-release.json`；
5. 上传 APK、`.sha256` 与 `plugin-release.json` 到 GitHub Release。

需要配置 Secrets：`LIFEHUB_KEYSTORE_BASE64`、`LIFEHUB_RELEASE_STORE_PASSWORD`、`LIFEHUB_RELEASE_KEY_ALIAS`、`LIFEHUB_RELEASE_KEY_PASSWORD`。索引仓库扫描 Release 后开 PR，合并后签名 `registry.json`。

## 数据与能力

- 能力：`ui.action`（任务增删改查、完成、排序、搜索、回收站）与 `storage.private`（任务、截止日期、优先级与回收站数据）。
- 不声明网络权限，任务内容只保存在插件私有数据库。

## 文档

- [插件开发指南](https://github.com/moke2585/lifehub/blob/main/docs/plugin-development.md)
- [插件 API](https://github.com/moke2585/lifehub/blob/main/docs/api.md)
- [APK 插件契约](https://github.com/moke2585/lifehub/blob/main/docs/apk-plugin-v1.md)
- [页面 schema v1](https://github.com/moke2585/lifehub/blob/main/docs/plugin-schema-v1.md)
