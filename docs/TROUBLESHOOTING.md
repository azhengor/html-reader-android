# 踩坑记录与排障手册

本文记录开发这个 App 时踩过的坑，以及真机出问题时怎么定位。
**每一条都对应一个真实修过的 bug**，附上症状和修法，方便后来者少走弯路。

---

## 一、真机打开是黑屏

### 症状

装上 App 后打开任何 HTML 都是一片黑，连单个带动画的 HTML 也打不开。

### 根因（三层）

| # | 根因 | 说明 |
| --- | --- | --- |
| 1 | 单文件导入丢了 `.html` 扩展名 | MIME 变成 `application/octet-stream` → WebView 拒绝渲染 |
| 2 | 用了 `local.docs` 作为虚拟域名 | 它其实是 Google 的**真实顶级域名** → 触发真实 DNS 查询 → 连不上 |
| 3 | 自写 `shouldInterceptRequest` | 部分 ROM / 重定向场景下**主文档请求不保证被拦截**（CB-10365 / crbug 830850）→ 请求真的发出去 |

### 修法

- 改用官方 `WebViewAssetLoader` + 保留域名 `appassets.androidplatform.net`
- 补回 `.html` 后缀
- 自己实现 `PathHandler`，显式控制 MIME / charset / 404
- **`shouldInterceptRequest` 绝不能返回 `null`** —— 返回 null 等于放行到真实网络

### 新增教训

> `shouldInterceptRequest` 一旦返回 `null`，WebView 就会真的把这个请求发到网络。
> 即便域名是保留域名、查不到 A 记录，一旦漏出去也是「连接超时」→ 用户看到一片黑。
> **对同 host 的所有请求都必须给出一个响应（哪怕是 404）。**

---

## 二、导入文件夹直接失败

### 症状

点「打开文件夹」→ 提示「导入失败」。根目录能列出内容，一遇子目录就整体失败。

### 根因

SAF 递归时把 **document URI** 当成 **tree URI** 传了下去：

```java
// ❌ 错误写法
Uri docUri = DocumentsContract.buildDocumentUriUsingTree(tree, docId);
copyTree(ctx, docUri, target);      // buildChildDocumentsUriUsingTree 要求 URI 含 /tree/ 段
```

`buildChildDocumentsUriUsingTree()` 要求 URI 里有 `/tree/` 段，
传 document URI（`/document/<id>`）进去会抛：

```
IllegalArgumentException: Invalid URI
```

### 修法

```java
// ✅ 正确写法：tree URI 全程不变，递归时只换 docId
children = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docIdOfThatDir)
```

### 顺带修的三个问题

| 问题 | 修法 |
| --- | --- |
| Android 11+ docId URL 编码 | `getTreeDocumentId()` 返回编码态（如 `DAD8-DC8D%3Akugou`），而 `buildChildDocumentsUriUsingTree` 要未编码的 → 加 `decodeDocId()`（`Uri.decode`） |
| tree URI 手拼 | 改用官方 `DocumentsContract.buildTreeDocumentUri(authority, rootId)` |
| 单个文件读失败拖垮整个导入 | 改为 catch 住并 `Log.w` 跳过；导入失败时 `deleteQuietly(dest)` 清掉半成品目录 |

---

## 三、能打开主页，但点不开子页面 ⭐

### 症状

App 能正常打开首页，但点击页面里的**章节小节卡片**毫无反应。

### 关键线索

先用 CDP 驱动真实 Chrome 复现点击链路（5/5 PASS）：
点击 `<a class="sec">` → 正常导航 → 子页面 776 个节点 → 18 个公式渲染 → 二级链接正常。

→ **问题 100% 在 App 侧，与内容无关。**

### 根因：三个缺陷叠加

| # | 缺陷 | 后果 |
| --- | --- | --- |
| 1 | 加载状态探测串用 `\|` 分隔，而 **127/128 个页面标题里都有竖线** | 探测串被切成 5 段，`url` 字段取到「媒体元素个数」→ 误判「加载失败」 |
| 2 | `pendingEntry` 只在主动打开时赋值，用户点击走 WebView 内部导航不会更新 | 降级时打开**首页**而非用户点的页面 → 看起来「点了没反应」 |
| 3 | `handleUrl()` 对 `file://` 既不匹配 HOST、scheme 也不是 http/https → 直接 `return true` | 降级后**所有链接点击被拦截且什么都不做** → 页面纹丝不动 |

### 缺陷 1 详解

```java
// ❌ 修复前
"return t+'|'+n+'|'+m+'|'+url;"     // t=title, n=节点数, m=媒体数, url=地址
```

```html
<title>1.1 正数和负数 · 互动课件 | 人教版七年级上册数学</title>
```

探测串实际变成：

```
1.1 正数和负数 · 互动课件 | 人教版七年级上册数学|776|7|https://...
                        ↑ 标题里的竖线
split[]  = 5 段        ← 应该是 4 段
title    = [1.1 正数和负数 · 互动课件]
nodes    = [0]         ← 实际是 776，字段错位
url      = [7]         ← 实际是地址，被切成了「媒体元素个数」
```

于是 `hijacked = !url.startsWith(ORIGIN)` 恒为 **true** → 每个子页面都被误判成加载失败。

**为什么只有首页能开**：首页标题是 `人教版初中数学 · 互动课件总目录`（不含竖线）→ 切 4 段正常。

误判率 **127/128**，与症状完全吻合。

### 修法

**① 改用控制字符 U+0001 分隔 + 段数校验**

```java
"return t+'\u0001'+n+'\u0001'+m+'\u0001'+url;"
...
String[] p = v.split("\u0001", -1);
if (p.length != 4) {
    // 段数异常 → 直接放过，绝不误判
    return;
}
```

**② 导航时跟踪目标**

```java
if (HOST.equals(u.getHost())) {
    trackNavigation(u);   // → pathHandler.resolveInBase(rel) 更新 pendingEntry
    return false;
}
```

**③ 放行 `file://` 内部跳转**

```java
if ("file".equals(sch)) {
    return false;   // 降级模式下必须放行
}
```

### 回归验证

把 App 的判定逻辑搬到 Node + Java 里，对**全部页面**跑一遍：

```
总页面数        = 128
旧逻辑误判数    = 127
新逻辑误判数    = 0
```

### 教训

> - **绝不要用可能出现在被测数据里的字符做分隔符。** 用 U+0001 这类控制字符，并校验段数。
> - **降级路径本身也必须有测试。** 用户报的往往不是主路径出错，而是降级后不可用。
> - **用全量回归代替逐个手测。** 128 页一次跑完，"127/128 误判" 这种结论一眼定性。

---

## 四、真机排障手册

### 抓日志

```bash
adb logcat -s HtmlReader
```

App 里所有关键决策都有日志，能直接看出卡在哪一步：

| 日志关键字 | 含义 |
| --- | --- |
| `导入文件夹 uri=…` | 导入开始 |
| `导入文件夹失败: …` | 导入异常，冒号后是具体原因 |
| `降级到 file:// 加载 …` | 虚拟域名加载失败，已切兼容模式 |
| `主文档加载失败 code=… desc=…` | 网络层错误（DNS / 连接被拒） |
| `主文档 HTTP 错误 code=404` | 虚拟路径映射不到文件 |
| `页面疑似加载失败 nodes=… title=… url=…` | 内容检测判定为失败 |
| `探测串段数异常 p.length=…` | 探测串格式异常（正常不应出现） |

### 常见现象对照表

| 现象 | 优先怀疑 |
| --- | --- |
| 一片黑屏 | WebView 版本过旧 / ROM 阉割 → 更新 WebView；再看日志有无「降级」 |
| 首页能开、子页面点不动 | 探测串分隔符问题 → 见本文第三节（已在 v1.0.0 修复） |
| 提示「导入失败」 | SAF 递归问题 → 见本文第二节（已在 v1.0.0 修复） |
| 公式不渲染、动画不动 | JS 被拒绝执行 → 检查 charset 是否为 `utf-8` |
| 页面排版很挤 | 视口配置 → `useWideViewPort` / `loadWithOverviewMode` |

### 开启 WebView 远程调试（进阶）

```bash
adb shell am set-debug-app --package com.kebiao.app
```

然后用 Chrome 桌面版访问 `chrome://inspect` 即可像调网页一样调试。

---

## 五、构建相关的坑

### 中文路径下 AGP 拒绝构建

```
Your project path contains non-ASCII characters.
```

解法：`gradle.properties` 里加

```properties
android.overridePathCheck=true
```

### `local.properties` 的反斜杠

Windows 下要转义，否则路径解析失败：

```properties
sdk.dir=C\:\\Users\\YourName\\path\\to\\sdk
```

### 验证 APK 里有没有新代码

`strings` 命令在 Git Bash 下不存在。用 Python 解析 dex 字符串池：

```python
import struct
d = open('classes.dex','rb').read()
n  = struct.unpack('<I', d[0x38:0x3c])[0]   # string_ids_size
off= struct.unpack('<I', d[0x3c:0x40])[0]  # string_ids_off
```

注意：

- 多 dex 工程里业务类常在 `classes2.dex` / `classes3.dex`，**每个 dex 都要扫**
- **方法名在 method_ids 表，不出现在 string_ids** —— 用 string_ids 搜方法名会误判「没编进去」
