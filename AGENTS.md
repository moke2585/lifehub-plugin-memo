# AGENTS.md — 任务清单插件

本文件约束 AI 助手在本仓库的工作方式。开始前先读 `CLAUDE.md`、`README.md` 与宿主 `docs/api.md`。

## 工作流程

1. 确认改动属于插件层（任务模型、页面、handler、APK provider）。
2. 修改任务字段时同步 `MemoPlugin.kt`、`MemoApkStorage` 快照、页面与 README。
3. 先改/加 `MemoPluginTest`，再改实现。
4. 运行验证。
5. 涉及备份/迁移/APK 时在真机验证。
6. 按 `[type]: 内容` 提交。

## 验证

```powershell
cd ..\lifehub
.\gradlew.bat :plugins:memo:testDebugUnitTest
.\gradlew.bat :dev-harness:validatePlugins
.\gradlew.bat :plugins:memo-apk:assembleDebug
```

真机：

- 安装 debug APK，确认任务列表、编辑、完成、回收站、搜索。
- 旧内置任务数据没有自动迁移器，需通过旧备份导入：旧版宿主导出 → 安装 APK → 新宿主导入。
- 卸载/重装：宿主不保留入口；重装后从备份恢复。

## 禁止

- 不要改变 `memos` / `memos_trash` 集合名或 payload 字段，除非提供迁移。
- 不要给协议 v1 增加分片；大响应应先升级协议并同步宿主。
- 不要把宿主 Compose、市场或备份管理器引入插件模块。
- 不要提交 keystore、口令或 GitHub Secrets。
- 不要跨仓库混提交。

## 提交格式

```text
[feat]: 新增日常任务倍率
[fix]: 修复回收站恢复后的排序
[docs]: 更新 APK 安装说明
```
