# 本机 Bot 任务 MCP

## 连接

Windows 桌面版通过「设置 → 能力扩展 → Bot 接入」提供 HTTP MCP、Agent Skills 和本机 stdio。三种接入方式共用相同的任务、访问范围和人工接管。使用时保持 CC GUI 运行，所选 CLI 需要已安装并启用。

「Bot 接入」和「MCP 服务」独立启用，令牌也分别管理。Bot 接入的 HTTP 默认端口为 `23942`，MCP 服务的端口为 `14300`。已有的 Bot 配置继续使用 Bot 接入的地址或本地 stdio 配置。

1. 在「权限管理」选择可访问的工作区、CLI、渠道和模型，保存访问范围。
2. 在「HTTP MCP」启用本机服务并保存。默认端口为 `23942`，实际地址为 `http://127.0.0.1:<端口>/mcp`。Web 和手机远程访问不转发该端口。可以直接停止服务和撤销令牌，无需重新读取权限设置。
3. 在「HTTP 鉴权令牌」添加接入方。新令牌默认遮蔽，同一次打开设置期间可以分别查看。可以复制令牌原文、通用 JSON 或 Codex TOML。Codex HTTP 配置使用 `ccgui-tasks-http`，可与原有 stdio 配置并存。应用数据库仅保存摘要。重新打开设置后可用之前保存的配置；找不到令牌时刷新对应接入方，其他接入方不受影响。保持配置文件私有。
4. 原生 MCP 客户端使用 `Streamable HTTP` 和 `Authorization: Bearer …`。本机「测试连接」接受 HTTP 令牌或 `Bearer …` 值，验证鉴权和工具发现，不创建任务。不能直接使用 HTTP MCP 的本机 Agent 可导出或复制 `ccgui-tasks` Skill，再使用「复制 Skill JSON」保存私有配置。Skill 通过 PowerShell 7 读取该文件并调用同一地址。

### 本地 stdio

已有 stdio 客户端可继续使用命名管道和原来的令牌。新接入建议生成并复制完整配置，配置模板需要填入有效的 stdio 令牌。本地「测试连接」使用同一个辅助程序和命名管道，初始化并读取四个工具，不启动任务。调用工具时仍重新鉴权。若辅助程序与主机版本不匹配，请使用安装包中随主机提供的辅助程序。刷新或停用 stdio 令牌不影响 HTTP 令牌；停用 HTTP 不影响 stdio。

使用 Codex 的 TOML 时，将完整配置里的 `command` 和环境变量填入：

```toml
[mcp_servers.ccgui-tasks]
command = 'C:\path\to\ccgui-task-mcp.exe'

[mcp_servers.ccgui-tasks.env]
CCGUI_TASK_PIPE_ID = "<配置中的 ID>"
CCGUI_TASK_TOKEN = "<配置中的令牌>"
```

## 工具

| 工具 | 参数 | 行为 |
| --- | --- | --- |
| `ccgui_task_create` | `engine`、`request_id`、`prompt`；可选 `workspace`、`channel`、`model`、`title` | `engine` 取 `claude`、`codex`、`omp`、`pi` 或 `opencode`。允许访问多个工作区时应传入工作区完整路径或 ID。返回 `task_id`。 |
| `ccgui_task_get` | `task_id`；可选 `result_offset`、`result_run_id` | 返回引擎、渠道标识、模型、控制权、`status`、`revision`、`can_continue` 和最近一轮已结束的结果。 |
| `ccgui_task_continue` | `task_id`、`revision`、`request_id`、`prompt` | 续接原 CLI 会话，沿用创建时的引擎、渠道和模型选择。使用最新 `revision`；所绑定的渠道被移除时发送失败。 |
| `ccgui_task_interrupt` | `task_id`、`revision` | 停止当前回合，保留会话。只在 Bot 拥有控制权时接受。 |

同一接入方重试时使用相同的 `request_id` 和参数，即使刷新了令牌也会查找原任务。重试仍需有权访问原工作区、CLI、渠道和模型，不会改在其他工作区执行。不同 HTTP 接入方可以使用相同的请求编号；升级前的历史请求仍可重试，历史记录有冲突时会拒绝请求。发送新指令时使用新的编号。`prompt` 最多包含 32,768 个 Unicode 字符。

出现 `HUMAN_IN_CONTROL` 时，等到 `ccgui_task_get` 返回 `can_continue: true` 再继续。后台同时运行一个 Bot 回合，其他人工会话照常运行。

CLI 输出在 CC GUI 中实时显示。回合结束后，`result` 按输出顺序返回面向用户的助手文本。若 `next_result_offset` 不为空，使用该偏移量及本次的 `result_run_id` 调用 `ccgui_task_get`，将各页 `result` 顺序拼接。偏移量为 UTF-8 字节数。开始下一轮之前先读完当前结果，以免上一轮查询失效。

Claude Code 和 Codex 支持选择 CC GUI 已配置的渠道。OMP、Pi 和 OpenCode 可以沿用各 CLI 的本机配置，也可以指定原生渠道；为这三个 CLI 指定模型时，填写 `provider/model`。未指定渠道时优先采用允许的默认渠道；指定了原生模型时优先采用对应的已允许渠道。未指定模型时，优先采用该渠道允许的默认模型，其次采用允许列表中的第一项。如果配置允许多项且无法确定默认值，工具会提示补充参数。

通过设置启用的任务使用 CC GUI 的常规 CLI 执行权限。工作区范围限制会话的创建和续接位置，文件访问仍由对应 CLI 的权限设置管理。已启动的任务不因修改访问范围、刷新密钥或停用访问自动终止。

## 接管与恢复

点击会话底部的「接管并输入」后，可以在原会话写草稿。若 Bot 回合仍在运行，先等待结束或手动停止。处于人工控制时，Bot 不能发新消息，也不能停止该会话。输入区失焦 1.5 秒或保持空白且 20 秒没有输入后会自动交还，也可以点击「交还给 Bot」。草稿、附件、输入法组合输入、等待人工回答和正在运行的人工回合都会保留人工控制。「正在交还给 Bot」期间只暂停当前任务的输入；交还失败后恢复人工输入。交还后需要 Bot 显式调用工具发送下一条消息。

Bot 断开连接时，CC GUI 继续执行已启动的回合。重新启动 CC GUI 时，未结束的回合会在 HTTP 和 stdio 接受请求前标为已中断。已绑定会话的任务可在原会话继续，不会重新执行上次指令。撤销授权不会中断已启动的回合。CLI 会话尚未创建时可在「本机 Bot 任务」侧栏停止当前回合；已创建后可在会话中接管并停止。
