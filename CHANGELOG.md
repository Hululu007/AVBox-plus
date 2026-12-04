# 更新日志

本仓库是 [XiaochangXu/AVBox](https://github.com/XiaochangXu/AVBox) 的个人 fork，版本号自成一条线，
与上游 Release 编号不通用（上游 1.4.x 与本仓库 1.3.x 没有继承关系）。

| 项 | 值 |
| --- | --- |
| 上游基线 | commit `a6da734`（上游 tag `v1.4.0`，其中 versionName 1.3.0 / versionCode 34） |
| 当前版本 | 1.3.2 / versionCode 37 |
| 应用 ID | `com.github.avbox.ztff`（独立签名，可与官方版并存安装） |
| 状态 | 已冻结，不再发版，见文末「停更说明」 |

---

## 1.3.2（versionCode 37）

这一版把备份能力从「设置页里的一对导出/导入按钮」重做成完整的备份恢复体系。

### 1. 备份入口合并为独立页

- 原先散在配置管理里的导入/导出，合并到独立页面 `Backup & Restore`（`BackupRestoreActivity`），
  从「我的 → Backup & Restore」进入。
- 页面按 `Local` / `WebDAV` 两组组织，每行一个动作，右侧显示当前状态（如 `All data`、`4 files`、`Connected`）。

### 2. WebDAV 备份与恢复

- 新增 `net/WebDavClient.kt`：基于 OkHttp 的最小 WebDAV 客户端，支持 `PROPFIND` 列目录、`PUT` 上传、
  `GET` 下载、`DELETE`，带 Basic 认证与进度回调。
- 新增 `data/WebDavConfig.kt`（含 `WebDavStore`）：服务器地址、账号、密码、远程目录、自动清理开关的读写。
  **凭据只存本机、不进备份包**，恢复时也不会被覆盖（`KV.importAll` 传入 `WEBDAV_PREFIX` 保护）。
- 服务设置页支持 `Test Connection`，成功后回写配置；备份上传后可自动只保留最新 10 个包。

### 3. 本地备份

- 备份固定写到应用外部私有目录 `files/backups`（免去每次手动选保存位置），文件名形如
  `avbox-backup-yyyyMMdd-HHmmss.zip`。
- `Local Backups` 弹层列出全部本地包（时间、大小），支持 **分享 / 删除 / 恢复**；删除保留行内二次确认。
- `res/xml/file_paths.xml` 增加备份目录，供 FileProvider 分享用。
- 新增 `util/AppRestart.kt`：恢复完成后重启进程，避免 Room / KV 持有旧连接读到半新半旧状态。

### 4. 恢复前预览

三条恢复入口（本地列表 / 系统文件选择器 / WebDAV 远程）统一为「先预览、再覆盖」：

- 只读取包里的 `meta.json` 与条目名，不落盘、不改任何状态；预览展示 **备份版本、创建时间、包含内容及大小**。
- 确认后才执行恢复，恢复完自动重启进程。
- 备份包先落到缓存（`avbox-preview.zip`）再复用，避免下载两次；用后即删。

### 5. 选择性备份

- 备份内容分为三类，可在 `Backup Contents` 弹层勾选（至少保留一项）：
  - `Settings & sources`（KV：源配置、播放设置、订阅列表、主题）
  - `Favorites & history`（Room 数据库：收藏、历史、追剧进度）
  - `Local source files`（`files/config` 下的本地源文件）
- 包格式 `schema` 升到 **2**，`meta.json` 新增 `sections` 字段声明本次打了哪几类；
  `schema=1` 的旧包没有该字段，按包内实际条目推断，行为与旧版一致。
- **只恢复包里真正有的内容**：不含 KV 就绝不调用 `KV.importAll`（该操作会先 `clearAll`），
  避免「只想恢复收藏，结果设置被清空」。
- `meta.sections` 只记录真正写入了内容的类别：勾了本地源但本机没有源文件时不会声明 `config`，
  恢复时也不会去动目标目录。
- 勾选结果持久化在 KV 键 `backup_sections`，重启后保留。

### 6. 修复

- `backup_sections` 未在 `KVKeySpec` 注册类型，`KV.get` 解码不到值，导致**勾选结果重启后丢失、
  永远回落到 All data**。已注册为 String，并在读取时显式传默认值。
- 备份包 `meta.json` 原先在写条目之前落盘，无法反映实际写入结果；改为所有条目写完后最后写 meta。

### 涉及文件

```
app/build.gradle.kts                                   版本号 37 / 1.3.2
app/src/main/AndroidManifest.xml                       注册 BackupRestoreActivity
app/src/main/java/com/github/avbox/osc/data/BackupManager.kt        包格式 v2、预览、按 sections 备份/恢复
app/src/main/java/com/github/avbox/osc/data/WebDavConfig.kt         WebDAV 配置与存储
app/src/main/java/com/github/avbox/osc/net/WebDavClient.kt          WebDAV 客户端
app/src/main/java/com/github/avbox/osc/ui/BackupRestoreActivity.kt  备份页宿主
app/src/main/java/com/github/avbox/osc/ui/page/BackupRestorePage.kt 页面（四行入口、两个弹层）
app/src/main/java/com/github/avbox/osc/ui/page/BackupRestoreViewModel.kt 状态与任务编排
app/src/main/java/com/github/avbox/osc/ui/page/SettingsPage.kt      移除旧备份入口
app/src/main/java/com/github/avbox/osc/ui/page/SettingsViewModel.kt 同步移除
app/src/main/java/com/github/avbox/osc/util/AppRestart.kt           恢复后重启
app/src/main/java/com/github/avbox/osc/util/KV.kt                   exportAll / importAll
app/src/main/java/com/github/avbox/osc/util/KVKeys.kt               WebDAV / backup_sections 键
app/src/main/java/com/github/avbox/osc/util/kv/KVKeySpec.kt         键类型注册
app/src/main/res/values*/strings.xml                                四套语言新增备份文案
app/src/main/res/xml/file_paths.xml                                备份目录分享路径
```

### 自测范围

在 Android 模拟器（1080×2400，API 36）上用 release 包逐项走查：

| 场景 | 结果 |
| --- | --- |
| 全量备份 | 产出 `sections: ["kv","db"]`，含 `kv.json` 与 `db/tvbox.db`（36 KB） |
| 只备份设置 | 单 `kv.json` 包，约 473 B；预览只显示 Settings 5 items |
| 只备份收藏记录 | 单 `db/tvbox.db` 包，约 988 B；预览只显示 Favorites 36 KB |
| 恢复「仅记录」包 | 进程重启正常，设置未被清空（`backup_sections` 仍保留） |
| 本地列表 → 预览 → 恢复 | 版本 / 时间 / 内容 / 大小正确，恢复后重启 |
| 系统文件选择器 → 预览 | `schema=1` 旧包按实际条目推断，显示 Settings + Favorites 两行 |
| WebDAV → 上传 | 连接测试成功，上传 1.2 KB 包，服务端可见 |
| WebDAV → 远程列表 → 预览 | 列表与预览内容正确 |
| 勾选持久化 | 重启应用、重进页面均保持 `1 selected` |

未覆盖：真机与跨设备迁移、旧版本真机产出的 `schema=1` 包（本次用等价构造包验证）、
超大备份包（>100 MB）与弱网/超时场景。

---

## 1.3.1（versionCode 36）

fork 起点。在上游 `a6da734` 之上首次加入备份/恢复能力（`BackupManager` 初版，
入口放在设置页，整包导出/导入，`schema=1`），并调整了应用 ID 与签名，使其可与官方版并存。

---

## 停更说明

- 上游已解除归档，并于 2026-12-04 发布了 1.4.1 的 APK（versionCode 45）。但其 `main` 分支仍停在
  `a6da734`，1.4.1 的界面重构（`Coui*` 系列页面与状态层）**没有推送到 GitHub**，只有二进制包，
  无从同步源码。
- 因此本 fork 冻结在 **1.3.2（versionCode 37）**：不再跟进上游改动，不再发新版本，
  已发布的 Release 与安装包保持可用。
- 版本号规则：未发布到 GitHub 之前不递增，多轮改动共用同一版本号。
