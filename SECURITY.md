# 安全策略

## 支持的版本

| 版本 | 收到安全更新 |
| --- | --- |
| 1.0.x | ✅ |

## 报告安全问题

**请不要用公开 Issue 报告安全问题。**

请通过 GitHub 的 [Private vulnerability reporting](https://docs.github.com/en/code-security/security-advisories/guidance-on-reporting-and-writing/privately-reporting-a-security-vulnerability) 提交私密报告。

报告时请提供：

- 受影响版本
- 问题描述与复现步骤
- 可能的利用方式
- 影响范围评估

维护者会在收到报告后尽快确认并开始修复。修复完成后会在下一个版本中发布，
并在 Release notes 里致谢报告者（除非你希望匿名）。

---

## 本应用的安全模型

本应用的定位是**纯本地阅读器**，安全设计如下：

### 隐私

- ✅ **零网络请求**。所有内容通过 `WebViewAssetLoader` 在本地拦截，不会发往任何服务器
- ✅ **不收集任何信息**。无统计、无崩溃上报、无账号体系
- ✅ **仅一个权限**：`INTERNET` —— 这是 Android WebView 组件加载任何内容所必需的，
  本应用不会实际使用它产生流量
- ✅ 导入的文档复制到 App 私有目录，**只读**，不会修改你的原始文件

### 权限模型

- 使用 Android **SAF（Storage Access Framework）**，不申请存储权限
- 用户在系统文件选择器里选什么，App 就只能读什么
- 无法访问设备上未被用户显式授权的文件

### 已知的安全取舍

| 取舍 | 说明 |
| --- | --- |
| **加载用户 HTML 会执行其中的 JS** | 这是 WebView 的固有行为，与浏览器一致。**请只打开你信任的内容。** |
| **虚拟域名同源策略被放宽** | 所有本地页面共享同一个 origin（`appassets.androidplatform.net`）。这是为了让 localStorage 跨页共享、相对路径正常工作。副作用是本地页面之间可以互相访问 DOM 与存储 —— 但这些内容都是用户自己导入的本地文件。 |
| **降级模式开启文件访问权限** | 当虚拟域名加载失败时，App 会退回 `file://` 模式并临时开启 `allowFileAccessFromFileURLs`。这会略微放宽限制，仅在降级期间生效。 |
| **`file://` 下的 localStorage 不共享** | 这是浏览器的既定行为，降级模式的已知功能限制。 |

### 关于打开不可信内容

虽然本应用本身没有漏洞，但**你打开的 HTML 内容由其作者负责**：

- 恶意网页可能尝试读取你在该 origin 下的 localStorage
- 恶意网页可能尝试发起网络请求（App 不会阻止页面自己发请求）

**建议只打开自己制作或来源可信的 HTML 内容。**
