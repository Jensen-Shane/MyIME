# 轻输入（LiteIME）

面向联想小新平板 Pro GT 11.1（TB710FU，Android 16 / API 36）的自用轻量化输入法：**原生 Kotlin + framework View、零联网**，重点适配外接原装键盘与触控板，同时支持大屏软键盘。

- 应用名：轻输入
- 包名：`com.liteime.input`
- 当前版本：`0.9.6`（versionCode 16）
- 最低 / 目标版本：Android 16（API 36），compileSdk 37
- 开发环境：Kotlin、Android Gradle Plugin 9.5.0、JDK 17

## 功能概览

### 外接键盘与候选

- 拼音全拼整句、简拼，支持长句与词频排序
- Win11 微软拼音风格候选条：每页固定 7 个候选，宽度随内容自适应，最长 740dp
- 空格上屏首选，数字键选词，← / → 或 PageUp / PageDown 翻页，Esc 取消组字
- 中文标点开关（关闭后统一输出英文半角标点）
- Shift 切换中 / 英，Caps Lock 与软键盘 Shift 双击 / 长按锁定大写
- Ctrl / Alt / Meta 组合键透传
- 输入中候选框独立于空闲悬浮小标签，跟随待输入区域（光标 / 选区）位置；空闲小标签默认停靠右下角，可拖动，透明度 40%–100% 可调
- 候选条右侧扩展栏：常用语、剪贴板、符号、表情与设置入口

### 大屏与软键盘

- 合并键盘与分体键盘两种布局，横屏默认分体、竖屏默认合并，可在设置中即时切换
- 横竖屏自适应，遵守 Android 16 大屏规范的双栏设置页
- 外观：跟随系统 / 浅色 / 深色，四种低饱和主题强调色（海湾蓝、松石青、陶土橙、石墨灰）

### 本地词库与学习（全部存本机）

- 用户词库：自造词、调频、首选记忆、上下文搭配联想（轻量 bigram，上限 1500 条）
- **扩展词库小包**：可独立启用 / 停用的 `.limext` / `.txt` 词包，不污染主词库；内置「交通工程专业词」示例包（62 条）
- 模糊音开关：平翘舌、前后鼻音
- 常用语（最多 40 条）与剪贴板历史（最多最近 24 条纯文本）
- 备份与恢复：导出 / 导入 `.litebackup`，包含常用语、用户词库、上下文与扩展词包

### 触控板手势（联想 ZUI 规则）

- **双指上下滑**：应用内页面滚动
- **三指下滑**：返回桌面
- **三指上滑**：打开最近任务 / 后台

> 三指上滑通过已启用的「轻输入」无障碍服务调用系统最近任务。该服务不读取窗口内容、不监听界面文本；如强行停止应用或清除数据，系统会关闭无障碍服务，需要到设置页「开始使用」第 4 行重新启用。

## 权限与隐私

- `SYSTEM_ALERT_WINDOW`：仅用于可拖动的悬浮候选条 / 空闲小标签
- 输入法服务：`BIND_INPUT_METHOD`
- 无障碍服务：`BIND_ACCESSIBILITY_SERVICE`，仅执行「最近任务」全局动作
- **不申请网络权限，零联网、无统计、无云同步**；学习记录与词库都保存在应用私有目录

## 构建

1. 安装 JDK 17 与 Android SDK（Platform 37 / Build-Tools 及 Platform-Tools）
2. 在工程根目录创建 `local.properties`，写入 SDK 路径，例如：

```properties
sdk.dir=D:\\Android_Sdk
```

3. 使用 Gradle 9.6.0（或 Android Studio）构建调试包：

```powershell
gradle :app:assembleDebug
```

产物位于 `app/build/outputs/apk/debug/app-debug.apk`。

> 仓库不包含 `local.properties`、Gradle 缓存、`build/` 输出与 APK。

## 目录结构

```text
app/src/main/
  java/com/liteime/input/   # 输入法服务、拼音引擎、候选窗、软键盘、触控板与设置页
  assets/                   # 内置拼音词典与交通工程示例词包
  res/                      # 资源与无障碍服务配置
docs/                       # 各阶段开发说明与真机截图存档
tools/                      # 词典分析 / 构建脚本
```

`docs/` 为开发过程存档，包含各版本验收说明与截图；当前行为以 `0.9.6` 源码为准。

## 说明

- 本项目针对联想小新平板 Pro GT（Android 16）开发与真机验证，其他设备未做适配。

## 许可证

本项目基于 [Apache License 2.0](LICENSE) 开源。

Copyright 2026 Jensen-Shane