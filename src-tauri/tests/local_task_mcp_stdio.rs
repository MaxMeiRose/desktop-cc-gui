#![cfg(windows)]

use std::{process::Stdio, time::Duration};

use serde_json::{json, Value};
use tokio::{
    io::{AsyncBufRead, AsyncBufReadExt, AsyncWrite, AsyncWriteExt, BufReader},
    net::windows::named_pipe::{NamedPipeServer, ServerOptions},
    process::Command,
    time::timeout,
};
use uuid::Uuid;

const TIMEOUT: Duration = Duration::from_secs(10);
const TEST_TOKEN: &str = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
const TASK_ID: &str = "stdio-test-task";

struct TestTaskHost {
    address: String,
    pending: NamedPipeServer,
}

impl TestTaskHost {
    fn new(pipe_id: &str) -> Self {
        let address = format!(r"\\.\pipe\ccgui-tasks-{pipe_id}");
        let pending = Self::create(&address, true);
        Self { address, pending }
    }

    fn create(address: &str, first: bool) -> NamedPipeServer {
        ServerOptions::new()
            .first_pipe_instance(first)
            .reject_remote_clients(true)
            .create(address)
            .expect("create fake task host pipe")
    }

    async fn accept(&mut self) -> NamedPipeServer {
        self.pending
            .connect()
            .await
            .expect("accept task pipe connection");
        let next = Self::create(&self.address, false);
        std::mem::replace(&mut self.pending, next)
    }
}

async fn write_frame(writer: &mut (impl AsyncWrite + Unpin), frame: Value) {
    writer
        .write_all(format!("{frame}\n").as_bytes())
        .await
        .expect("write JSON frame");
    writer.flush().await.expect("flush JSON frame");
}

async fn read_frame(reader: &mut (impl AsyncBufRead + Unpin)) -> Value {
    let mut frame = String::new();
    reader.read_line(&mut frame).await.expect("read JSON frame");
    assert!(frame.ends_with('\n'), "incomplete JSON frame: {frame:?}");
    serde_json::from_str(&frame).expect("parse JSON frame")
}

async fn rpc_response(
    stdin: &mut (impl AsyncWrite + Unpin),
    stdout: &mut (impl AsyncBufRead + Unpin),
    id: u64,
    method: &str,
    params: Value,
) -> Value {
    let response = timeout(TIMEOUT, async {
        write_frame(
            stdin,
            json!({"jsonrpc": "2.0", "id": id, "method": method, "params": params}),
        )
        .await;
        read_frame(stdout).await
    })
    .await
    .unwrap_or_else(|_| panic!("timed out waiting for {method} response"));

    assert_eq!(response["jsonrpc"], "2.0", "{method}: {response}");
    assert_eq!(response["id"], id, "{method}: {response}");
    response
}

async fn rpc(
    stdin: &mut (impl AsyncWrite + Unpin),
    stdout: &mut (impl AsyncBufRead + Unpin),
    id: u64,
    method: &str,
    params: Value,
) -> Value {
    let response = rpc_response(stdin, stdout, id, method, params).await;
    assert!(response.get("error").is_none(), "{method}: {response}");
    response.get("result").expect("missing RPC result").clone()
}

async fn authenticate_through_pipe(
    stdin: &mut (impl AsyncWrite + Unpin),
    stdout: &mut (impl AsyncBufRead + Unpin),
    server: &mut TestTaskHost,
    id: u64,
    method: &str,
    params: Value,
    authorized: bool,
) -> Value {
    let serve = async {
        let mut peer = BufReader::new(server.accept().await);
        let request = read_frame(&mut peer).await;
        let reply = if authorized { json!({"Ok":{}}) } else { json!({"Err":"TASK_UNAUTHORIZED"}) };
        write_frame(peer.get_mut(), reply).await;
        (request, peer)
    };
    let (response, served) = tokio::join!(
        rpc_response(stdin, stdout, id, method, params),
        timeout(TIMEOUT, serve),
    );
    if !authorized {
        assert_eq!(response["error"]["data"]["reason"], "TASK_UNAUTHORIZED", "{method}: {response}");
        assert!(response.get("result").is_none(), "{method}: {response}");
    }
    let (request, _peer) = served.expect("expected a credential check on the task pipe");
    assert_eq!(request, json!({"token":TEST_TOKEN,"tool":{"operation":"check_access"}}));
    response
}

async fn call_through_pipe(
    stdin: &mut (impl AsyncWrite + Unpin),
    stdout: &mut (impl AsyncBufRead + Unpin),
    server: &mut TestTaskHost,
    id: u64,
    name: &str,
    arguments: Value,
) -> Value {
    let host_result = json!({"task_id": TASK_ID, "status": "completed"});
    let serve = async {
        let mut peer = BufReader::new(server.accept().await);
        let request = read_frame(&mut peer).await;
        write_frame(peer.get_mut(), json!({"Ok": &host_result})).await;
        (request, peer)
    };
    let (forwarded, served) = tokio::join!(
        rpc(
            stdin,
            stdout,
            id,
            "tools/call",
            json!({"name": name, "arguments": arguments}),
        ),
        timeout(TIMEOUT, serve),
    );
    let (request, _peer) = served.expect("timed out serving fake task host reply");
    assert_eq!(request["token"], TEST_TOKEN);
    assert_ne!(forwarded["isError"], true, "{name}: {forwarded}");
    assert_eq!(forwarded["structuredContent"], host_result);
    let content = &forwarded["content"][0];
    assert_eq!(content["type"], "text");
    let text = content["text"].as_str().expect("task reply text");
    assert_eq!(
        serde_json::from_str::<Value>(text).expect("parse task reply text"),
        host_result
    );
    request
}

#[tokio::test]
async fn local_task_mcp_stdio_round_trip() {
    let pipe_id = Uuid::new_v4().simple().to_string();
    let mut server = TestTaskHost::new(&pipe_id);
    let mut child = Command::new(env!("CARGO_BIN_EXE_ccgui-task-mcp"))
        .env_clear()
        .env("CCGUI_TASK_PIPE_ID", &pipe_id)
        .env("CCGUI_TASK_TOKEN", TEST_TOKEN)
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .kill_on_drop(true)
        .spawn()
        .expect("launch ccgui-task-mcp");
    let mut stdin = child.stdin.take().expect("piped MCP stdin");
    let mut stdout = BufReader::new(child.stdout.take().expect("piped MCP stdout"));

    let initialized = authenticate_through_pipe(
        &mut stdin,
        &mut stdout,
        &mut server,
        1,
        "initialize",
        json!({
            "protocolVersion": "2025-06-18",
            "capabilities": {},
            "clientInfo": {"name": "local-task-mcp-stdio-test", "version": "1"}
        }),
        true,
    ).await["result"].clone();
    assert_eq!(initialized["protocolVersion"], "2025-06-18");
    assert_eq!(initialized["serverInfo"]["name"], "ccgui-tasks");
    assert_eq!(
        initialized["serverInfo"]["version"],
        env!("CARGO_PKG_VERSION")
    );
    assert!(initialized["capabilities"]["tools"].is_object());
    timeout(
        TIMEOUT,
        write_frame(
            &mut stdin,
            json!({"jsonrpc": "2.0", "method": "notifications/initialized"}),
        ),
    )
    .await
    .expect("timed out sending initialized notification");

    let listed = authenticate_through_pipe(&mut stdin, &mut stdout, &mut server, 2, "tools/list", json!({}), true)
        .await["result"].clone();
    let tools = listed["tools"].as_array().expect("tool list");
    let mut names: Vec<_> = tools
        .iter()
        .map(|tool| tool["name"].as_str().expect("tool name"))
        .collect();
    names.sort_unstable();
    assert_eq!(
        names,
        [
            "ccgui_task_continue",
            "ccgui_task_create",
            "ccgui_task_get",
            "ccgui_task_interrupt",
        ]
    );

    let input_schema = |name: &str| {
        &tools
            .iter()
            .find(|tool| tool["name"] == name)
            .unwrap_or_else(|| panic!("missing tool {name}"))["inputSchema"]
    };
    let create_schema = input_schema("ccgui_task_create");
    let required = create_schema["required"]
        .as_array()
        .expect("required Create fields");
    assert!(required.iter().any(|field| field == "engine"));
    assert!(!required.iter().any(|field| field == "model"));
    let engine_schema = &create_schema["properties"]["engine"];
    assert_eq!(engine_schema["type"], "string");
    let mut engines: Vec<_> = engine_schema["enum"]
        .as_array()
        .expect("Create engine enum")
        .iter()
        .map(|engine| engine.as_str().expect("engine name"))
        .collect();
    engines.sort_unstable();
    assert_eq!(engines, ["claude", "codex", "omp", "opencode", "pi"]);
    assert_eq!(create_schema["properties"]["workspace"]["type"], "string");
    assert_eq!(create_schema["properties"]["channel"]["type"], "string");
    assert_eq!(create_schema["properties"]["model"]["type"], "string");

    let get_schema = input_schema("ccgui_task_get");
    assert_eq!(get_schema["required"], json!(["task_id"]));
    let get_properties = &get_schema["properties"];
    assert_eq!(get_properties["result_offset"]["type"], "integer");
    assert_eq!(get_properties["result_offset"]["minimum"], 0);
    assert_eq!(get_properties["result_run_id"]["type"], "string");

    for (id, name, arguments) in [
        (
            3,
            "ccgui_task_get",
            json!({"task_id": TASK_ID, "unexpected": true}),
        ),
        (
            4,
            "ccgui_task_create",
            json!({"request_id": "no-engine", "prompt": "Check the task"}),
        ),
        (
            5,
            "ccgui_task_create",
            json!({"engine": "unsupported", "request_id": "unknown-engine", "prompt": "Check the task"}),
        ),
    ] {
        let rejected = rpc(
            &mut stdin,
            &mut stdout,
            id,
            "tools/call",
            json!({"name": name, "arguments": &arguments}),
        )
        .await;
        assert_eq!(rejected["isError"], true, "{name} {arguments}: {rejected}");
        assert_eq!(
            rejected["content"][0]["text"], "INVALID_TASK_REQUEST",
            "{name} {arguments}"
        );
    }

    let request = call_through_pipe(
        &mut stdin,
        &mut stdout,
        &mut server,
        6,
        "ccgui_task_get",
        json!({"task_id": TASK_ID}),
    )
    .await;
    assert_eq!(
        request,
        json!({"token": TEST_TOKEN, "tool": {"operation": "get", "task_id": TASK_ID}})
    );

    let result_offset = 4_294_967_296_u64;
    let result_run_id = "stdio-test-run";
    let request = call_through_pipe(
        &mut stdin,
        &mut stdout,
        &mut server,
        7,
        "ccgui_task_get",
        json!({"task_id": TASK_ID, "result_offset": result_offset, "result_run_id": result_run_id}),
    )
    .await;
    assert_eq!(
        request["tool"],
        json!({
            "operation": "get",
            "task_id": TASK_ID,
            "result_offset": result_offset,
            "result_run_id": result_run_id
        })
    );

    for (id, engine, model) in [
        (8, "claude", Some("claude-sonnet-4-6")),
        (9, "codex", Some("gpt-5.4")),
        (10, "codex", None),
        (11, "omp", Some("provider/model")),
        (12, "pi", Some("provider/model")),
        (13, "opencode", Some("provider/model")),
    ] {
        let mut arguments = json!({
            "engine": engine,
            "request_id": format!("stdio-create-{id}"),
            "prompt": "Check the task"
        });
        if let Some(model) = model {
            arguments["model"] = json!(model);
        }
        let native_provider = matches!(engine, "omp" | "pi" | "opencode");
        if native_provider {
            arguments["workspace"] = json!("selected-workspace");
            arguments["channel"] = json!("provider");
        }
        let request = call_through_pipe(
            &mut stdin,
            &mut stdout,
            &mut server,
            id,
            "ccgui_task_create",
            arguments,
        )
        .await;
        let tool = &request["tool"];
        assert_eq!(tool["operation"], "create");
        assert_eq!(tool["engine"], engine, "{request}");
        assert_eq!(tool["model"], json!(model), "{request}");
        assert_eq!(
            tool.get("workspace").and_then(Value::as_str),
            native_provider.then_some("selected-workspace")
        );
        assert_eq!(
            tool.get("channel").and_then(Value::as_str),
            native_provider.then_some("provider")
        );
    }

    drop(stdin);
    let status = timeout(TIMEOUT, child.wait())
        .await
        .expect("ccgui-task-mcp did not exit after stdin closed")
        .expect("wait for ccgui-task-mcp");
    assert!(status.success(), "ccgui-task-mcp exited with {status}");
}

#[tokio::test]
async fn local_task_mcp_stdio_rejects_invalid_tokens_before_tool_discovery() {
    let pipe_id = Uuid::new_v4().simple().to_string();
    let mut server = TestTaskHost::new(&pipe_id);
    let mut child = Command::new(env!("CARGO_BIN_EXE_ccgui-task-mcp"))
        .env_clear()
        .env("CCGUI_TASK_PIPE_ID", &pipe_id)
        .env("CCGUI_TASK_TOKEN", TEST_TOKEN)
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .kill_on_drop(true)
        .spawn()
        .expect("launch ccgui-task-mcp");
    let mut stdin = child.stdin.take().expect("piped MCP stdin");
    let mut stdout = BufReader::new(child.stdout.take().expect("piped MCP stdout"));

    for (id, method) in [(1, "initialize"), (2, "tools/list")] {
        let response = authenticate_through_pipe(&mut stdin, &mut stdout, &mut server, id, method, json!({}), false).await;
        assert!(response["error"]["message"].as_str().unwrap().contains("Local stdio configuration"));
        assert!(!response.to_string().contains(TEST_TOKEN));
    }
}

#[tokio::test]
async fn local_task_mcp_stdio_reports_a_missing_token_to_the_client() {
    let mut child = Command::new(env!("CARGO_BIN_EXE_ccgui-task-mcp"))
        .env_clear()
        .env("CCGUI_TASK_PIPE_ID", Uuid::new_v4().simple().to_string())
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .kill_on_drop(true)
        .spawn()
        .expect("launch ccgui-task-mcp");
    let mut stdin = child.stdin.take().expect("piped MCP stdin");
    let mut stdout = BufReader::new(child.stdout.take().expect("piped MCP stdout"));
    let response = rpc_response(&mut stdin, &mut stdout, 1, "initialize", json!({})).await;
    assert_eq!(response["error"]["data"]["reason"], "TASK_MCP_TOKEN_MISSING");
    assert!(response["error"]["message"].as_str().unwrap().contains("CCGUI_TASK_TOKEN"));
}
