## 📖 HTML 阅读器 v1.0.0 —— 首个正式版本

一个能打开**任意** HTML 文件 / 文件夹的纯离线 Android 阅读器。

---

### ✨ 特性

- 📂 **打开任意文件夹** —— 递归复制整棵目录树，保留全部相对路径
- 📄 **打开任意单个 HTML 文件** —— 自动连带父目录导入，`../assets/xxx.js` 这类引用不丢
- ✅ **完整支持** JavaScript / CSS / 数学公式渲染 / 交互逻辑
- 📱 **全形态适配** —— 手机竖屏横屏、平板竖屏横屏、大屏桌面模式
- 💾 **进度跨设备同步** —— 导出 / 导入 localStorage 快照，电脑手机无缝衔接
- 📑 **内置页面列表** —— 相当于给文档配了个书签
- 🔒 **零网络请求**，不收集任何信息

### 📦 关于这个 APK

- 体积约 **477 KB** —— 因为**里面没有任何预置内容**
- 仅一个权限：`INTERNET`（Android WebView 组件加载内容所必需，本应用不产生实际流量）
- 使用 **debug 签名**。正式上架前请自行生成 release 签名

### 📱 安装方法

1. 下载 `html-reader-debug.apk`
2. 传到手机上点击安装
3. 系统提示「未知来源应用」时允许即可

> 最低要求 Android 7.0（API 24）。国产 ROM 若 WebView 被阉割，请先到应用商店更新 WebView。

### 🔐 关于「打开后一片黑屏」

这是本版本修掉的主要问题之一。App 内置三层保险：

1. 官方 `WebViewAssetLoader` 拦截（保证主文档一定被拦下）
2. `serveLocal()` 统一收口，**永不返回 null**（null = 放行到真实网络 = 黑屏）
3. 主文档失败时自动降级 `file://` 兼容模式，并明确提示用户

排障请抓日志：

```bash
adb logcat -s HtmlReader
```

日志对照表见仓库里的 [`docs/TROUBLESHOOTING.md`](https://github.com/azhengor/html-reader-android/blob/main/docs/TROUBLESHOOTING.md)。

### 📄 源码

完整源码、构建说明与踩坑记录都在仓库里：

**https://github.com/azhengor/html-reader-android**

MIT 许可证，欢迎提 Issue 和 PR。

---

> 本项目**不包含任何第三方内容**。你用 App 打开的网页内容版权归各自作者所有。
