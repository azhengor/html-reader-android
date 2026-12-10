# 📖 HTML 阅读器 for Android

> 一个能打开**任意** HTML 文件 / 文件夹的纯离线 Android 阅读器。
> 无广告、无追踪、无账号、**APK 内不含任何预置内容**。

[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](LICENSE)
[![Android 7.0+](https://img.shields.io/badge/Android-7.0%2B-green.svg)](https://developer.android.com/about/versions)
[![API](https://img.shields.io/badge/API-24%2B-blue.svg)](https://developer.android.com/about/versions)
[![Size](https://img.shields.io/badge/APK-~470%20KB-brightgreen.svg)](https://github.com/)

---

## ✨ 这是什么

一个 **477 KB** 的 Android WebView 应用，用来在手机上打开你存储里的本地网页内容。

它的定位是**通用阅读器**，不是某个特定网站的专用客户端：

- 📂 打开**任意文件夹**（含子目录、相对路径资源完整保留）
- 📄 打开**任意单个 HTML 文件**
- ✅ 完整支持页面内的 **JavaScript / CSS / 公式渲染 / 交互逻辑**
- 🔒 纯本地运行，**零网络请求**，不收集任何数据
- 📦 **APK 里没有任何预置内容** —— 体积小、无隐私争议

> 换句话说：交互式教学课件放进去能正常跑，任何人的 HTML 放进去也一样能跑。

---

## 📸 功能一览

| 功能 | 说明 |
| --- | --- |
| 📂 打开文件夹 | 通过系统文件选择器授权，**递归复制**整棵目录树到 App 私有目录 |
| 📄 打开单个文件 | 自动连带其父目录一并导入，保证 `../assets/xxx.js` 这类相对引用不丢 |
| 📑 页面列表 | 列出当前文档下所有 HTML，直接跳转（内置书签） |
| 🔄 最近打开 | 起始页列出最近文档，一键恢复 |
| 💾 导出进度 | 把 localStorage 全量快照存成 JSON，可传回电脑 |
| 📥 导入进度 | 选 JSON 文件 → 写回 localStorage → 自动刷新 |
| ↩️ 返回 | 系统返回键 = 浏览器式后退历史 |
| ☰ 悬浮菜单 | App 注入到页面里的原生圆钮，任何 HTML 都能用 |

### 进度跨设备同步

同一个文档在电脑和手机上的 localStorage 是隔离的。
用「导出进度 / 导入进度」就能把打卡位置、答题记录、已读标记搬过去。

---

## 🚀 安装

### 直接下载 APK

前往 **[Releases](../../releases)** 页面下载最新版本的 `html-reader-debug.apk`。

安装时系统会提示「未知来源应用」，允许即可（这是所有非商店应用的通用提示）。

### 从源码构建

```bash
git clone https://github.com/azhengor/html-reader-android.git
cd html-reader-android

# 用 Android Studio 直接打开，等待 Gradle 同步后即可运行
```

命令行构建：

```bash
# 需要 JDK 17 + Android SDK (compileSdk 34)
./gradlew assembleDebug
# 产物：app/build/outputs/apk/debug/app-debug.apk
```

---

## 🔧 原理：为什么能正确显示本地网页

这是本项目技术上最值得说明的部分。

### 问题：直接用 `file://` 会坏掉

`file://` 协议下，每个页面都是一个**独立的 opaque origin**，导致：

- ❌ `localStorage` 按文件隔离 → 页面记的进度无法跨页累计
- ❌ 跨目录相对路径（`../assets/`）容易失效
- ❌ 一些 WebView 版本会直接拒绝渲染 → **一片黑屏**

### 方案：虚拟域名 + 官方 `WebViewAssetLoader`

把本地文件映射到一个**保留域名**下：

```
https://appassets.androidplatform.net/docs/index.html
       └── Google 保留域名，无真实 DNS 查询
```

所有页面因此**同源**，行为与电脑浏览器完全一致：

- ✅ `localStorage` 全局共享
- ✅ 相对路径原样工作，**HTML 一行都不用改**
- ✅ 依然是纯本地拦截，零网络流量

### 三个容易踩的坑（都在代码里处理了）

**① 官方 `InternalStoragePathHandler` 的两个问题**

反编译 `androidx.webkit` 后发现它的 `handle()`：

- 成功时 `WebResourceResponse` 的 charset 传 `null` → 真机 WebView 会**拒绝执行**无 charset 的 JS
- 文件不存在时返回 `(null, null, null)` 空响应 → 既不是 404 也没提示 → **纯黑屏**

所以本项目自己实现 `PathHandler`（见 `DocsPathHandler.java`），把 MIME / charset / 404 全部显式控制住。

**② MIME 兜底契约**

未知扩展名、无扩展名一律回退 `text/html`，**绝不返回 `application/octet-stream`** —— 那会让 WebView 拒绝渲染。

**③ 探测串的分隔符**

页面标题里经常出现竖线，例如：

```html
<title>1.1 正数和负数 · 互动课件 | 人教版七年级上册数学</title>
```

早期版本用 `|` 拼接探测串再 `split("\\|")`，
标题里的竖线会把探测串**多切一段**，导致字段全部错位 → 误判「加载失败」→ 页面全部打不开。

正确做法：用 **U+0001 控制字符**分隔 + **段数校验**。

> 更多踩坑记录见 [`docs/TROUBLESHOOTING.md`](docs/TROUBLESHOOTING.md)。

---

## 🏗️ 项目结构

```
html-reader-android/
├── app/
│   ├── build.gradle
│   └── src/main/
│       ├── AndroidManifest.xml
│       ├── java/com/kebiao/app/
│       │   ├── MainActivity.java      # 主界面、WebView 配置、导航、降级逻辑
│       │   ├── DocsPathHandler.java    # 虚拟路径 → 本地文件的映射器
│       │   ├── DocSource.java          # SAF 导入：递归复制目录树 / 单文件
│       │   ├── ProgressStore.java      # localStorage 快照存取
│       │   └── RecentStore.java        # 最近打开记录
│       └── res/                       # 图标与主题
├── docs/
│   └── TROUBLESHOOTING.md             # 踩坑记录与排障方法
├── gradle/wrapper/                    # Gradle Wrapper（8.4）
├── build.gradle
├── settings.gradle
└── LICENSE
```

---

## ⚙️ 技术栈

- **语言**：Java 17
- **最低版本**：Android 7.0（API 24）
- **目标版本**：Android 14（API 34）
- **唯一依赖**：`androidx.webkit:webkit:1.11.0`（`WebViewAssetLoader`）
- **权限**：仅 `INTERNET`（WebView 机制所需，实际不产生流量）

---

## 📱 适配

- 📱 手机竖屏 / 📱 手机横屏
- 📲 平板竖屏 / 📲 平板横屏
- 🖥️ 大屏与桌面模式

视口策略与浏览器一致：

```java
s.setUseWideViewPort(true);      // 按设备实际宽度算 CSS px
s.setLoadWithOverviewMode(true); // 内容窄时自动缩放
```

旋转屏幕后自动重算布局并重新派发 `resize` 事件。

---

## ❓ 常见问题

<details>
<summary><b>打开后一片黑屏？</b></summary>

先看日志：

```bash
adb logcat -s HtmlReader
```

App 里所有关键决策都有日志输出，能直接看出卡在哪一步。
常见原因是设备 WebView 版本过旧或被 ROM 阉割 —— 到应用商店更新 WebView 即可。
</details>

<details>
<summary><b>能打开首页，但子页面点不动？</b></summary>

这是 2024 年前后的一个真实 bug（详见 `docs/TROUBLESHOOTING.md`）。
根因是加载状态探测串的分隔符与页面标题冲突，导致子页面被误判为「加载失败」。
本项目已修复并加了全量回归测试。
</details>

<details>
<summary><b>需要开存储权限吗？</b></summary>

不需要。Android 11+ 通过 SAF（系统文件选择器）授权，
用户选什么 App 就只能读什么，App 也拿不到全局存储权限。
</details>

<details>
<summary><b>导入的文件原会被修改吗？</b></summary>

不会。导入是**复制**到 App 私有目录，本地文档全程只读。
</details>

<details>
<summary><b>外部链接怎么处理？</b></summary>

`http` / `https` 的站外链接会交给系统浏览器打开，应用内页面则留在 App 里。
</details>

---

## 🤝 贡献

欢迎提交 Issue 和 PR：

- 🐛 **Bug 反馈**：请附上 `adb logcat -s HtmlReader` 的输出
- 💡 **功能建议**
- 🔧 **代码改进**

改代码时请保持这几条原则：

1. **判宁可放过也不误判** —— 不确定的分支应当 `return` 放过，只有明确证据才走失败路径
2. **降级路径也要测** —— 主路径正常不代表降级路径可用
3. **不要用可能出现在被测数据里的字符做分隔符**

---

## 📄 许可证

[MIT](LICENSE) © HTML Reader Contributors

本项目**不包含任何第三方内容**。你用 App 打开的网页内容版权归各自作者所有，
与本项目无关。

---

## ⭐ 如果有帮助

如果这个项目帮到了你，欢迎点个 ⭐ Star。
遇到问题也欢迎开 Issue —— 报 bug 时附上日志能让我更快定位。
