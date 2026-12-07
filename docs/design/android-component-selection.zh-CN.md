# CC GUI 移动端组件选型

优先采用 Android 平台组件和有明确维护来源的开源库。选型检查 API 26 兼容性、许可证、依赖、维护状态，以及能否保留 CC GUI 的流式输出和历史浏览行为。

| 范围 | 组件与选择 | 替换范围 |
| --- | --- | --- |
| 消息列表 | 使用 AndroidX [RecyclerView 1.4.0](https://developer.android.com/jetpack/androidx/releases/recyclerview) 和 [DiffUtil](https://developer.android.com/reference/androidx/recyclerview/widget/DiffUtil) | 会话结构变化时计算列表差异；流式文本只更新对应消息行。保留桌面历史游标、工具折叠状态和阅读位置。 |
| 连接表单 | 使用 [Material Components for Android 1.13.0](https://github.com/material-components/material-components-android/releases/tag/1.13.0) | `TextInputLayout` 和 `TextInputEditText` 负责字段标签、行内错误和授权码显隐。Material 主题仅应用于表单，其余页面沿用现有主题。 |
| Markdown | 继续使用 [CommonMark Java](https://github.com/commonmark/commonmark-java)，先评估版本升级的 Android 兼容性 | 保留 Markdown 原文、表格横滑和安全链接处理。候选 [Markwon](https://github.com/noties/Markwon/releases/tag/v4.6.2) 可简化部分原生渲染，但发布年代较早，且需协调现有 CommonMark 依赖和表格交互。 |
| 剪贴板与网络 | 继续使用 Android [ClipboardManager](https://developer.android.com/develop/ui/views/touch-and-input/copy-paste) 和 [OkHttp](https://github.com/square/okhttp) | Android 处理跨应用复制和系统反馈；OkHttp 负责网络连接。应用继续处理会话分组、鉴权协议及流式事件。 |

## 实施顺序

1. 通过 Android Gradle Plugin 构建，保留 Java、原生 Views、包名和签名。使用 Google Maven 解析 AndroidX 的 AAR、资源和传递依赖，Windows 脚本统一运行测试、构建与签名。
2. 聊天页使用 `RecyclerView` 并按消息行更新，验证长会话向上翻页、流式跟随、会话切换、工具折叠和复制行为。
3. 连接表单使用 Material 文本输入组件，保留局域网地址粘贴、授权和等待批准流程。历史读取继续由桌面游标驱动，消息行同时接收实时更新；评估 AndroidX Paging 或异步列表差异计算时，分别验证分页、流式文本与滚动位置。
