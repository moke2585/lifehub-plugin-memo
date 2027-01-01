# CLAUDE.md — 任务清单插件

本文件供 AI 助手快速理解本仓库。开始前同时阅读 `README.md` 与宿主 [CLAUDE.md](https://github.com/moke2585/lifehub/blob/main/CLAUDE.md)。

## 项目定位

LifeHub 第一方任务清单插件，以独立 headless APK 分发。宿主渲染页面，插件通过 `ContentProvider` 提供 manifest、页面、action、data 与备份。

- 插件 ID / APK 包名：`com.lifehub.plugin.memo`
- Provider authority：`com.lifehub.plugin.memo.provider`
- 版本 1.3.1（versionCode 9），数据 schema 1
- 页面 6，action 30
- 能力：`ui.action`、`storage.private`、`notification.schedule`
- APK 协议 v1（内联，不使用分片）

## 模块与关键文件

| 路径 | 作用 |
|---|---|
| `build.gradle.kts` | `:plugins:memo` 共享库 |
| `src/main/java/com/lifehub/app/plugins/MemoPlugin.kt` | 模块入口、action/data handler、任务模型 |
| `src/main/assets/plugins/com.lifehub.plugin.memo/manifest.json` | manifest、页面、快捷创建、小组件、搜索 |
| `src/main/assets/plugins/com.lifehub.plugin.memo/pages/*.json` | 6 个声明式页面（纯 v2 单轨源文件） |
| `src/main/assets/plugins/com.lifehub.plugin.memo/pages/subtasks.json` | 子任务管理页（添加、重命名、勾选、删除、完成率） |
| `src/test/java/com/lifehub/app/plugins/MemoPluginTest.kt` | 44 项单元测试 |
| `src/test/java/com/lifehub/app/plugins/MemoAiToolTest.kt` | 11 项 AI 工具测试 |
| `src/test/java/com/lifehub/app/plugins/MemoPackageValidationTest.kt` | 包自检（dev-harness 校验 manifest 与页面 schema） |
| `apk/build.gradle.kts` | `:plugins:memo-apk` application |
| `apk/src/main/java/com/lifehub/plugin/memo/apk/MemoApkProvider.kt` | provider 方法分发（含 `schedule` / `scheduledTask`） |
| `apk/src/main/java/com/lifehub/plugin/memo/apk/HostScheduleClient.kt` | 保存提醒后通知宿主重新排程 |
| `apk/src/main/java/com/lifehub/plugin/memo/apk/MemoApkStorage.kt` | 插件自有 SQLite + 快照导入导出 |

## 数据

| 集合 | 内容 |
|---|---|
| `memos` | 任务、截止日期、优先级、图标、置顶、重复规则、单次提醒、子任务 |
| `memos_trash` | 30 天回收站 |
| `memo_settings` | 每日提醒开关/时间/内容与逾期自动完成设置 |

APK 使用自有 SQLite；宿主备份通过 `exportBackup` / `importBackup` 交换 `PluginDataSnapshot`。宿主当前没有任务清单自动迁移器，旧内置任务数据通过**旧备份导入**（宿主 `PluginBackupManager` 的 `collections` → 快照桥接）迁移。

## 构建与测试

本仓库独立构建（ADR-0016）：通过 Maven 构件依赖宿主发布的插件 SDK（版本见 gradle.properties 的 lifehubSdkVersion），无需检出宿主或其他插件仓库：

```powershell
.\gradlew.bat testDebugUnitTest      # 单元测试 + 包自检（dev-harness 校验 manifest 与页面 schema）
.\gradlew.bat :plugins:memo-apk:assembleDebug
```

产物：`apk/build/outputs/apk/debug/memo-apk-debug.apk`。

## APK 运行

- 协议 v1：`version` 显式返回 `1`，不使用分片。
- 单次 Binder 上限 512 KiB；`MemoApkProvider.jsonBundle` 超限返回错误。
- 任务数据通常很小；不要在 data 中返回全量回收站大字段。
- 卸载 APK 会删除插件数据库；宿主不再保留入口，重新安装后需要从备份恢复。

## 发布

- `manifest.version` 与 `apk/build.gradle.kts` 的 `versionName` 一致。
- 发布前提升 `versionCode`。
- 推送 `v*` 标签运行 `.github/workflows/release.yml`；工作流自 ADR-0016 起独立构建，不再检出宿主；所需 Secrets 不变（四个签名 Secrets）。
- 索引扫描 PR 合并后签名 `registry.json`。

## 列表与快速添加

- 展示顺序由 `orderForDisplay` 决定：已完成沉底 → 紧急度排序时置顶优先 → 时间分组（已逾期 / 今天 / 本周 / 以后 / 日常），组内沿用 `sortTasks`，保证分组标题连续。
- `toDataItem` 的右侧 `trailing` 只放相对时间，绝对日期留在副标题；逾期与今天到期用负色，日常任务用正色。
- 快速添加只保留输入框，键盘搜索/完成键触发 `quick_add`；筛选与排序是同一行的两个 `selector`。
- 每日提醒：设置保存在 `memo_settings` 集合（单条 `id: default`），页面用 `memo_settings` 数据源展示动态提醒状态（下次通知时间、待发任务提醒数、预计提醒条数）并通过 `fieldValues` 回填控件；使用 `when` 条件折叠：关闭每日提醒时隐藏下级配置，选「最高紧急」时隐藏「排行前几名」滑块；支持每日提醒频率（每天 / 工作日 / 周末）、常用时段预设、提醒内容即时预览、以及新任务（快速添加/AI 添加）截止默认提醒策略；修改时间/频率或重新开启时重置 `lastDailyFiredDate`；`querySchedule` / `runScheduledTask` 供宿主调度器调用，保存后通过 `HostScheduleClient` 调宿主 `scheduleSync` 重新排程。入口是列表页顶栏的 `settings` 齿轮图标。
- 逾期任务自动完成：同一份 `memo_settings` 里的 `autoCompleteOverdue`（默认关闭），由 `set_auto_complete_overdue` 动作修改；`loadTasks` / `loadSummary` 读取前调用 `autoCompleteOverdue` 把已过截止日期的未完成任务标记为已完成。
- 重复任务：任务 payload 的 `repeat` 为 `none/daily/weekly/monthly`；`complete` 与逾期自动完成调用 `completeTaskRecord`，在原任务写入 `spawnedNextId` 并生成下一期（重置子任务勾选状态），保证重复点击/撤销后再完成幂等。
- 任务级单次提醒：payload 的 `remindAt` / `remindedAt`；编辑页提供 `remindPreset` 快捷选项（不提醒 / 截止当天 / 提前 1 天 / 今晚 19:00 / 明早 09:00 / 自定义）并拦截新设过去时间防误触发；列表卡片区分「待提醒」友好相对时间与「已提醒」状态；快速添加写上具体时间（如 `明天 18:00 交报告`）会自动挂上单次提醒；`querySchedule` 取每日提醒与未触发任务提醒的最早时间，`runScheduledTask` 触发后写 `remindedAt` 防重复；每日提醒用 `lastDailyFiredDate` + 频率校验防止重复或非生效日发送。
- 子任务：payload 的 `subtasks`（`id/title/done`）；编辑页点「管理子任务」自动保存新建任务或修改草稿并直达子任务页，列表卡片有子任务时在三点菜单提供直达入口；独立 `subtasks` 页面采用 `pane` 宽屏分栏布局，支持回车连续添加、分号/换行批量添加、待完成在前/已完成沉底分组、右滑勾选/左滑删除（带原位撤销）、同组上移/下移、重命名状态提示与「取消重命名」按钮、全部子任务勾选完成时通过 Snackbar 与 `actionButton` 一键完成主任务；列表卡片用 `progress` / `progressLabel` 展示完成率，摘要数据源在存在子任务时追加「子任务完成」指标。
- 列表滑动完成/删除的 `swipePositionalThreshold` 为 0.4（宿主默认 0.6）。
- `parseQuickAdd` 保留时间文本并放回标题；支持 日常、N天后、周末、月底、大后天 等令牌；「日常」前缀覆盖解析出的日期。
- `quickAdd` 在未写日期时按当前筛选给默认值（今天、7 天内 → 今天截止），成功后回显解析结果并提供撤销。

## 约定与陷阱

- 修改任务字段时保持 `MemoPlugin` 与 `MemoApkStorage` 的快照 schema 一致。
- 不要改变集合名 `memos` / `memos_trash`，除非提供迁移。
- 日常任务倍率、置顶、回收站状态、重复规则、提醒与子任务都在 payload 内，新增字段带默认值以兼容旧数据（dataSchemaVersion 仍为 1）。
- 不要把宿主 Compose 或市场逻辑引入本模块。
- 协议 v1 不要使用分片；如需大响应，先升级协议并同步宿主。

## 提交格式

```text
[feat]: 新增日常任务倍率
[fix]: 修复回收站恢复后的排序
[docs]: 更新 APK 安装说明
```
