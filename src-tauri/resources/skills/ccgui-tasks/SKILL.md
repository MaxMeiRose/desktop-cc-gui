---
name: ccgui-tasks
description: 使用本机 CC GUI 的 HTTP MCP 创建、查询、续接或停止已获授权的 Bot 任务。用于能在 CC GUI 所在电脑运行 PowerShell 7 的 Agent，包括没有原生 MCP 功能的客户端。
---

# CC GUI 任务

保持 CC GUI 运行，并在「设置 → 能力扩展 → Bot 接入」启用 HTTP MCP。请用户新增一个接入方，将生成的通用 JSON 配置保存为本机私有文件，只提供文件路径。不要把配置、令牌或响应中的私有内容写入技能目录、日志或聊天。此服务仅可从 CC GUI 所在电脑连接。

## 调用

在同一个 PowerShell 7 进程内定义并调用下面的函数。`$configPath` 是用户提供的私有配置文件路径。首次可调用 `Invoke-CcguiTask -ConfigPath $configPath` 检查鉴权并获取四个工具的参数说明；该调用不会创建任务。

```powershell
[Console]::OutputEncoding = [System.Text.UTF8Encoding]::new($false)

function Invoke-CcguiTask {
    param(
        [Parameter(Mandatory)][string]$ConfigPath,
        [ValidateSet('create', 'get', 'continue', 'interrupt')][string]$Action,
        [hashtable]$Arguments = @{}
    )
    $config = Get-Content -LiteralPath $ConfigPath -Raw | ConvertFrom-Json -AsHashtable
    $endpoint = $config.mcpServers['ccgui-tasks']
    $address = [uri]$endpoint.url
    if (-not $address.IsAbsoluteUri -or $address.Scheme -ne 'http' -or $address.Host -ne '127.0.0.1' -or
        $address.AbsolutePath -cne '/mcp' -or $address.Query -or $address.Fragment -or $address.UserInfo) {
        throw 'Use the loopback address exported by CC GUI.'
    }
    $authorization = $endpoint.headers.Authorization
    if ($authorization -cnotmatch '^Bearer ccgui_[a-f0-9]{64}$') {
        throw 'Use the complete HTTP JSON configuration for the authorized Bot.'
    }
    $headers = @{ Authorization = $authorization; Accept = 'application/json, text/event-stream' }
    $post = @{
        Uri = $address; Method = 'Post'; Headers = $headers; ContentType = 'application/json; charset=utf-8'
        NoProxy = $true; MaximumRedirection = 0; TimeoutSec = 12; ErrorAction = 'Stop'
    }
    $initialize = @{ jsonrpc = '2.0'; id = 1; method = 'initialize'; params = @{
        protocolVersion = '2025-11-25'; capabilities = @{}; clientInfo = @{ name = 'ccgui-skill'; version = '1' }
    } }
    $hello = Invoke-RestMethod @post -Body ($initialize | ConvertTo-Json -Depth 8 -Compress)
    if ($hello.result.serverInfo.name -ne 'ccgui-tasks' -or -not $hello.result.protocolVersion) {
        throw 'CC GUI did not complete the MCP handshake.'
    }
    $headers['MCP-Protocol-Version'] = $hello.result.protocolVersion
    $notification = @{ jsonrpc = '2.0'; method = 'notifications/initialized' }
    $null = Invoke-RestMethod @post -Body ($notification | ConvertTo-Json -Compress)
    $request = @{ jsonrpc = '2.0'; id = 2; method = 'tools/list'; params = @{} }
    if ($Action) {
        $request.method = 'tools/call'
        $request.params = @{ name = "ccgui_task_$Action"; arguments = $Arguments }
    }
    $reply = Invoke-RestMethod @post -Body ($request | ConvertTo-Json -Depth 12 -Compress)
    if ($reply.error) { throw $reply.error.message }
    if ($reply.result.isError) { throw $reply.result.content[0].text }
    if ($Action) { $reply.result.structuredContent } else { $reply.result.tools }
}
```

| 操作 | 参数 |
| --- | --- |
| `create` | `engine`、`request_id`、`prompt`；可选 `workspace`、`channel`、`model`、`title`。记录返回的 `task_id`。 |
| `get` | `task_id`；有 `next_result_offset` 时，用它作为 `result_offset`，并传当前 `result_run_id` 读取后续内容。 |
| `continue` | `task_id`、最新 `revision`、`request_id`、`prompt`；只在 `can_continue` 为 `true` 时调用。 |
| `interrupt` | `task_id`、最新 `revision`。只停止当前回合。 |

按用户授权选择任务和工作区。重试同一请求时复用 `request_id` 和原参数。遇到 `HUMAN_IN_CONTROL` 等待人工交还；鉴权失败时请用户检查对应接入方的授权，不要刷新其他 Bot 的令牌。
