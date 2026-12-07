# 远程会话协议

桌面界面、远程客户端和本地 MCP 均通过 CC GUI 的 `chat_session` 模块发送和中断会话。CLI 的选择、续接标识和运行状态由主机管理。MCP 仍使用现有四个工具；`ccgui_task_get` 读取主机保存的本轮回复，使用 `result_run_id` 与 `next_result_offset` 分页。传输压缩不改变回复原文或会话状态。

## 连接与兼容

远程客户端连接 CC GUI 的 `/ws`，沿用内网访问令牌或外网设备配对和批准。原生移动端可以使用标准 WebSocket、JSON 和 gzip，无需依赖浏览器接口或 Tauri IPC。

- 客户端支持新版协议时在连接地址中添加 `protocol=2`；能解码 gzip 时再添加 `encoding=gzip`。建立连接后，主机以文本 JSON 确认可用格式：`{"type":"hello","version":"<CC GUI 版本>","protocol":2,"encoding":"gzip"}`。若 `encoding` 为 `identity`，使用原格式。应用版本与协议版本分别表示。
- 未指定协议版本或主机不支持请求的协议版本时，继续使用原有 JSON 消息；旧主机的 `hello` 不含 `protocol` 和 `encoding`。客户端发出的 `invoke` 始终为文本 JSON。
- 收到确认 gzip 的 `hello` 后，客户端可以收到两种下行消息：普通 UTF-8 JSON，或包含一个 gzip 数据流的二进制消息。部分中继也用二进制承载普通 JSON，可通过起始字节 `1f 8b` 区分。解压后的数据为原始 UTF-8 JSON，限制为 16 MiB；应按接收顺序解码和分发。
- 主机只尝试压缩 16 KiB 至 16 MiB 的聊天事件和成功的历史读取响应，压缩能缩小消息时才发送 gzip。48 KiB 至 512 KiB 的历史响应比较 gzip 1 与 gzip 6，选用体积较小的结果；其余可压缩消息使用 gzip 1。历史响应在加入发送队列前完成压缩，短增量仍按收到的顺序发送 JSON。外网中继透传文本和二进制，桌面端在中继进行 Base64 编码之前压缩消息。

## 会话操作与恢复

请求形状是 `{"type":"invoke","id":1,"cmd":"send_message","args":{"engine":"codex","workspacePath":"<工作区>","prompt":"继续"}}`。响应为 `response`，其 `id` 与请求相同；成功时包含 `ok: true` 和 `payload`，失败时包含 `ok: false` 和 `error`。`send_message` 接受可选的 `sessionId` 用于续接，返回 `runId` 和可用的 `sessionId`。会话增量以 `{"type":"event","name":"engine://event","payload":[...]}` 推送。使用 `interrupt_session` 中断普通会话，使用 `load_session_page` 分页读取记录。MCP 任务的控制权仍由现有授权和人工接管规则管理。

远程发送的引擎事件带有可选的 `remoteRequestId` 和 `workspacePath`。会话 ID 可用时，主机在一条事件上附带 `remotePrompt`，包含用户输入的 `text`、主机时间 `ts`（毫秒）及可选的 `images`。旁观端先处理该用户消息，再处理同一事件中的引擎输出。发送端可用提交的 `runId` 与 `remoteRequestId` 匹配，保留已显示的消息。继续使用同一进程时，实际的 `runId` 可能不同。现有客户端可忽略这些新增字段。

协议 2 在推送队列遗漏事件时发送 `{"type":"resync","reason":"event_gap"}`。客户端接到此消息或重连后，应刷新会话记录；正在运行的会话可在本轮结束后刷新，避免覆盖仍在接收的内容。页面使用既有历史读取命令恢复已打开的会话。实时推送不提供离线事件重放，完整记录以主机保存的会话记录为准。

## 工作区会话分页

`list_workspace_sessions` 接收 `workspacePath`、可选的 `limit` 和 `after`，只读取已登记工作区内未归档的会话。默认每页 20 条，最多 50 条。主机按更新时间（缺失时取创建时间）、引擎和会话 ID 降序排列，返回 `{sessions, nextCursor}`；下一页将 `nextCursor` 原样作为 `after` 传回，值为 `null` 时结束。旧版主机仍可通过 `list_sessions` 提供本地分页所需的数据。

## 移动端会话信息

`get_mobile_session_info` 接收 `engine` 和可选的 `sessionId`，返回 `{model, effort, mobilePermissionMode}`。模型和思考等级来自主机的会话记录；`mobilePermissionMode` 是手机发送未指定权限时引擎采用的模式。读取不会启动 CLI 或修改设置。旧主机未提供该命令时，手机仍可显示会话列表和历史消息中已有的配置值。

`get_mobile_composer_options` 接收 `engine`、`workspacePath`、可选的 `sessionId` 和 `providerId`。返回 `{mobilePermissionMode, models, efforts, permissions}`；`includeModels` 为 `true` 时读取模型目录，模型条目为 `{id, label}`。列表使用所在工作区的 CLI 和当前渠道，不返回渠道凭据。客户端通过原 `send_message` 提交选中的 `model`、`effort` 和 `permission`，续接时保留原 `sessionId`。手机选择显式权限时一并提交 `mobileComposer: true`，主机重新核对该模式是否可用。

桌面端明确报告未提供 `get_mobile_composer_options` 时，移动端通过 `list_engine_models` 读取会话所在工作区的模型目录，通过 `list_engines` 读取对应 CLI 声明的思考配置和权限能力。连接超时或桌面端处理失败时，直接提示当前错误。

## 移动端历史分页

`load_session_page` 和 `load_remote_session_page` 接受可选的 `mobilePageBytes`。设置后返回 `{messages, nextBefore, byteLimitApplied: true}`，保留用户及助手文本、思考、工具参数和结果。主机按 UTF-8 JSON 编码后的页面大小分页，预算限制在 32 至 256 KiB；单条记录超过预算时独立返回，字段内容不截断。未指定该字段的旧版主机仍可按 `limit` 和 `nextBefore` 翻页。

读取最新页（不传 `beforeSeq`）时，客户端可以同时提供 `mobileHistoryRevision`。初次请求传空字符串；之后传最近一次响应中缓存的 `historyRevision`。版本标识覆盖这个最新页的正文、活动详情和翻页游标。标识相同时，主机返回 `historyUnchanged: true`、相同的 `historyRevision` 及空 `messages` 数组，客户端继续使用现有记录和游标。标识不同时，主机返回最新页和新的标识。没有缓存或主机没有返回标识时，客户端仍按普通历史页处理；读取较早页继续使用原有游标。

`load_session_page` 和 `load_remote_session_page` 接受可选的 `mobileTextBytes`。提供时，返回 `{messages, nextBefore, byteLimitApplied: true}`，每条消息仅包含 `seq`、`role` 和原始 `text`，只保留用户和助手的非空文本。主机按 UTF-8 JSON 编码后的消息数组大小分页，字节预算限制在 32 至 256 KiB；单条消息超过预算时独立返回，不截断文本。下一页仍使用 `beforeSeq: nextBefore`，直到 `nextBefore` 为 `null`。

两项字节预算均未提供时，返回原始历史页及桌面端使用的子代理历史。移动端优先使用 `mobilePageBytes`，传输中断时可减小单页行数重试，仍保留思考和工具详情。
