# Phase 5（0.8.0）输入选项、用户词库管理与备份恢复说明

版本：`0.8.0`（versionCode 8），纯本地 Kotlin + framework View，零联网，无新增权限。

## 本阶段新增

### 1. 输入选项：中文标点开关
- 设置页新增「输入选项」卡片，包含「中文标点」开关（默认开启）。
- 开启：中文模式下外接键盘与软键盘的标点键输出中文标点（`，。？！“”《》；、` 等，与原逻辑一致）。
- 关闭：中文模式仍正常打汉字，但标点统一输出英文半角（`, . ? ! : ; " ' ( )`），写代码、公式或英文句子时不用来回切中英；外接键盘和软键盘都生效。
- 开关状态保存在 `shared_prefs/liteime.xml` 的 `chinese_punct`，服务实时读取，无需重启输入法。

### 2. 用户词库与学习记录管理
- 设置页新增「用户词库与学习记录」卡片，显示「已记住 N 个词 · M 条首选记忆（仅本机）」。
- 「查看与编辑词条」打开管理对话框：
  - 分两段展示「自造词与调频词（词、拼音、已选次数）」和「首选记忆（输入拼音时优先的词）」。
  - 每条右侧可单独删除，删除后立即写回 `files/user_dict.tsv` 并通知输入法刷新候选缓存；输入法在线时当前组字会自动重算。
  - 底部「清空全部」可连同自造词、调频记录和首选记忆一起清空，带二次确认；不影响常用语、扩展词库和各项设置。
- 测试框失焦或重新打开设置页时自动从磁盘重读词库，学习记录数字保持最新。

### 3. 备份与恢复
- 设置页新增「备份与恢复」卡片：
  - 「导出备份」用系统文件选择器保存一个 `.litebackup` 文件，默认名 `轻输入备份-yyyyMMdd-HHmm.litebackup`。
  - 「恢复备份」用系统文件选择器选入备份文件，先解析并弹出确认（显示备份时间、包含的常用语 / 用户词库 / 扩展词包数量），确认后覆盖恢复。
- 备份内容（JSON 格式，内部文件用 Base64 原样保存）：
  - 设置项（`shared_prefs/liteime.xml` 全部键值，包括中文标点、主题、强调色、软键盘布局、模糊音、剪贴板开关、扩展词包启停集合等）；
  - 常用语 `files/phrases.tsv`；
  - 用户词库 `files/user_dict.tsv`；
  - 剪贴板历史 `files/clip_history.txt`；
  - 扩展词库小包 `files/ext_packs/*.limext`（名称与内容）。
- 恢复前先完整解析校验，不是合法轻输入备份或文件损坏时直接提示且不改动现有数据；文件大小上限 3 MB。
- 恢复后设置页重新加载并重建界面（配色、深浅色、词库、常用语、剪贴板、用户词库全部刷新），同时调用服务 `onBackupRestored()` 从磁盘重载所有数据、重新加载扩展词包并刷新候选条/软键盘/扩展面板。

## 真机验证（联想小新平板 Pro GT 11.1，TB710FU，Android 16 / API 36）

| 项目 | 操作 | 结果 |
| --- | --- | --- |
| 中文标点开启 | 测试框输入 `nihao`，按外接键盘逗号键 | 上屏「你好，」，中文逗号正常 |
| 中文标点关闭 | 点「输入选项 → 中文标点」关为「已关闭」，输入 `ceshi` 再按逗号 | 上屏「测试,」，汉字正常、标点变英文半角；`liteime.xml` 写入 `chinese_punct=false` |
| 软键盘标点随开关 | 中文标点关闭时呼出软键盘、中文模式下点逗号键 | 上屏英文 `,`（截图 10） |
| 用户词库学习 | 输入 `nihao` 后按数字 2 选第二候选 | `user_dict.tsv` 生成 `W 拟好 nihao 1` 与 `P nihao 拟好` |
| 词库对话框 | 打开「查看与编辑词条」 | 显示 1 个词、1 条首选记忆；两段分组、拼音次数、删除按钮正常 |
| 单条删除 | 分别点调频词和首选记忆的「删除」 | 列表立即变为「共 0 个词、0 条首选记忆」；文件对应行被移除，空态出现且「清空全部」置灰 |
| 清空全部 | 录入学习记录后点「清空全部」并确认 | 二次确认框正常，确认后词库归零、卡片摘要更新 |
| 导出备份 | 含 1 条常用语、用户词库、1 个已启用扩展词包、松石青配色、中文标点关闭时导出 | 生成 3.67 KB `.litebackup`；Toast「已导出备份（1 条常用语 · 1 个扩展词包）」；解析确认 prefs 含 `[demo_traffic]` 启停集合、teal、`chinese_punct=false`，各文件和词包内容齐全 |
| 恢复确认框 | 选备份文件 | 显示「备份时间：2026-12-25 10:32；包含：1 条常用语 · 用户词库 · 1 个扩展词包」及覆盖提示 |
| 恢复后恢复状态 | 先把配色切回海湾蓝、删除词包、清空常用语与词库、开启中文标点，再恢复备份 | 配色回到松石青、中文标点回到关闭、常用语恢复、用户词库恢复、扩展词包显示「已启用」 |
| 恢复后服务同步 | 恢复后不重启输入法，测试框输入 `jtgc` | 候选条首位出现「1 交通工程」，说明扩展词包已重新加载且配色为松石青（截图 07） |
| 深色模式 | 系统夜间模式下查看新增卡片 | 文字、按钮、描边、浅色背景块对比正常（截图 08、09） |
| 干净重置 | 清理测试数据后重新激活轻输入 | `files/` 仅剩空 `ext_packs/`，`liteime.xml` 仅 `<string name="soft_layout">merged</string>`，设置页回到海湾蓝浅色默认顶部 |

### 测试中发现并修复的问题
1. **备份漏掉 StringSet 类型的设置**：`SharedPreferences.all` 里 `ext_enabled_packs` 是 `Set<String>`，首版 `BackupManager` 只处理 Boolean/Int/Long/Float/String，导致备份里丢了扩展词包启停集合；恢复后词包文件虽在但显示「已停用」。已修复为导出时写 JSON 数组、恢复时写回 `putStringSet`，并用第二份备份验证「已启用」及 `jtgc` 候选生效。
2. **设置页用户词库摘要不同步**：在设置页测试框里选词后，卡片摘要要等离开页面才刷新；已在测试框失焦和打开词库对话框时重读 `user_dict.tsv` 并刷新卡片。

## 源码变更清单
- `app/src/main/java/com/liteime/input/BackupManager.kt`（新建）：`create / parseMeta / restore`，含 JSON 包装、Base64 文件与词包、StringSet 偏好、合法性校验与原子写回。
- `UserDict.kt`：`load()` 改为先清空再读（支持从磁盘重载）；新增 `wordCount/preferredCount/snapshotWords/snapshotPreferred/removeWord/removePreferred/clearWords/clearPreferred/clearAll`。
- `LiteImeService.kt`：新增 `KEY_CHINESE_PUNCT`、`isChinesePunctuationEnabled()`；外接键盘中文标点与软键盘标点键均受开关控制；新增 `onUserDictChanged()`、`onBackupRestored()`。
- `MainActivity.kt`：新增「输入选项」「用户词库与学习记录」「备份与恢复」三张卡片及交互；`toggleChinesePunct()`、`showUserDictDialog()`、`confirmClearUserDict()`、`exportBackup()`、`pickBackupFile()`、`finishExportBackup()`、`prepareImportBackup()`、`applyBackup()`；`onActivityResult` 拆分处理扩展词包导入 / 备份导出 / 备份恢复；`onResume` 与 `buildUi` 刷新新卡片；测试框失焦同步词库；提示文案与副标题更新到 0.8.0。
- `app/build.gradle.kts`：`versionCode = 8`、`versionName = "0.8.0"`。

## 截图索引（`docs/phase5/`，除特别说明外 3200×2000）
- `00-横屏-浅色-设置页顶部.jpg`：0.8.0 重置后默认设置页
- `01-横屏-输入选项与用户词库卡.jpg`：输入选项、中文标点开关、用户词库卡片
- `02-用户词库管理对话框.jpg`：词条与首选记忆分组、删除按钮
- `03-中文标点关闭后输入英文逗号.jpg`：中文模式下输出「测试,」
- `04-导出备份完成.jpg`：导出成功 Toast（含常用语与扩展词包数量）
- `05-恢复备份确认.jpg`：恢复确认框（备份时间与内容摘要）
- `06-恢复后词包已启用与配色恢复.jpg`：恢复后松石青配色、词包「已启用」
- `07-恢复后输入交通工程简拼候选.jpg`：恢复后 `jtgc` 出「1 交通工程」
- `08-深色-备份与恢复.jpg`：深色模式备份与恢复卡片
- `09-深色-输入选项与用户词库.jpg`：深色模式输入选项与用户词库卡片
- `10-软键盘-中文标点关闭-英文逗号.jpg`：软键盘中文模式在关闭中文标点后打英文逗号

## 安装与数据位置
- APK：`D:\MyIME\app\build\outputs\apk\debug\app-debug.apk`（9,022,178 字节，2026-12-25 10:30）
- 应用数据（均在本机）：`files/phrases.tsv`、`files/user_dict.tsv`、`files/clip_history.txt`、`files/ext_packs/*.limext`、`shared_prefs/liteime.xml`。
- 备份文件默认由系统文件选择器保存到用户选择的位置（通常为「下载」）。
- 当前平板已重置为干净默认状态（轻输入为当前输入法，软件盘默认合并，无常用语 / 用户词库 / 剪贴板 / 扩展词包，未导出测试备份）。