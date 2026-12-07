use std::io::{self, BufRead, Read, Write};
use std::time::Duration;

use serde_json::{json, Value};
use tokio::io::{AsyncWriteExt, BufReader};
use tokio::net::windows::named_pipe::ClientOptions;

use crate::protocol::{self, Envelope, Reply, Tool};

struct Endpoint {
    address: String,
    token: String,
}

impl Endpoint {
    fn from_env() -> Result<Self, &'static str> {
        let id = std::env::var(protocol::PIPE_ENV).map_err(|_| "TASK_MCP_PIPE_ID_MISSING")?;
        let address = protocol::address(&id).map_err(|_| "INVALID_TASK_PIPE")?;
        let token = std::env::var(protocol::TOKEN_ENV).map_err(|_| "TASK_MCP_TOKEN_MISSING")?;
        if token.is_empty() {
            return Err("TASK_MCP_TOKEN_MISSING");
        }
        Ok(Self { address, token })
    }

    fn send(&self, runtime: &tokio::runtime::Runtime, tool: Tool, timeout: Duration) -> Reply {
        runtime.block_on(async {
            tokio::time::timeout(timeout, request(&self.address, &self.token, tool))
                .await
                .unwrap_or_else(|_| Err("TASK_MCP_TIMEOUT".into()))
        })
    }
}

async fn request(address: &str, token: &str, tool: Tool) -> Reply {
    let mut data = serde_json::to_vec(&Envelope {
        token: token.into(),
        tool,
    })
    .map_err(|_| "INVALID_TASK_REQUEST")?;
    data.push(b'\n');
    if data.len() > protocol::FRAME_LIMIT {
        return Err("INVALID_TASK_REQUEST".into());
    }
    let client = ClientOptions::new()
        .open(address)
        .map_err(|_| "TASK_MCP_HOST_UNAVAILABLE")?;
    let mut client = BufReader::new(client);
    client
        .get_mut()
        .write_all(&data)
        .await
        .map_err(|_| "TASK_MCP_HOST_UNAVAILABLE")?;
    let response = protocol::frame(&mut client)
        .await
        .ok_or("TASK_MCP_HOST_UNAVAILABLE")?;
    serde_json::from_slice::<Reply>(&response).map_err(|_| "TASK_MCP_INVALID_RESPONSE")?
}

fn rpc_error(id: Value, code: i64, message: &str) -> Value {
    json!({"jsonrpc":"2.0","id":id,"error":{"code":code,"message":message}})
}

fn connection_error(id: Value, reason: &str) -> Value {
    let (reason, message) = match reason {
        "TASK_MCP_PIPE_ID_MISSING" => (reason, "CCGUI_TASK_PIPE_ID is missing. Copy the full configuration from CC GUI > Bot Access > Local stdio."),
        "INVALID_TASK_PIPE" => (reason, "CCGUI_TASK_PIPE_ID is invalid. Use the ID from the full local stdio configuration."),
        "TASK_MCP_TOKEN_MISSING" => (reason, "CCGUI_TASK_TOKEN is missing. Copy the full configuration from CC GUI > Bot Access > Local stdio."),
        "TASK_UNAUTHORIZED" => (reason, "The stdio token is invalid or has been replaced. Use the full Local stdio configuration, then reconnect. HTTP tokens cannot be used with stdio."),
        "INVALID_TASK_REQUEST" => ("TASK_MCP_HELPER_VERSION_MISMATCH", "The desktop app and stdio helper use different versions. Use the helper bundled with your CC GUI installation."),
        "TASK_MCP_HOST_UNAVAILABLE" | "TASK_MCP_TIMEOUT" => (reason, "Could not reach CC GUI. Keep the desktop app running and use its Local stdio configuration on the same Windows logon."),
        _ => ("TASK_MCP_CONNECTION_FAILED", "Could not verify the local stdio connection. Check that CC GUI is running and try again."),
    };
    json!({"jsonrpc":"2.0","id":id,"error":{"code":-32000,"message":message,"data":{"reason":reason}}})
}

fn respond(
    frame: Value,
    runtime: &tokio::runtime::Runtime,
    endpoint: &Result<Endpoint, &'static str>,
) -> Option<Value> {
    let id = frame.get("id")?.clone();
    let params = &frame["params"];
    if frame["jsonrpc"].as_str() != Some("2.0") {
        return Some(rpc_error(id, -32600, "Invalid request"));
    }
    let result = match frame["method"].as_str() {
        Some("ping") => json!({}),
        Some(method @ ("initialize" | "tools/list")) => {
            let access = endpoint.as_ref().map_err(|error| error.to_string()).and_then(|endpoint| {
                endpoint.send(runtime, Tool::CheckAccess, Duration::from_secs(4))
            });
            if let Err(reason) = access {
                return Some(connection_error(id, &reason));
            }
            if method == "initialize" { protocol::initialize(params) } else { protocol::tools() }
        }
        Some("tools/call") => {
            let reply = protocol::parse_tool(params).and_then(|tool| {
                endpoint.as_ref().map_err(|error| error.to_string())?
                    .send(runtime, tool, Duration::from_secs(20))
            });
            protocol::tool_result(reply)
        }
        _ => return Some(rpc_error(id, -32601, "Method not found")),
    };
    Some(json!({"jsonrpc":"2.0","id":id,"result":result}))
}

pub(super) fn run() -> Result<(), Box<dyn std::error::Error>> {
    let endpoint = Endpoint::from_env();
    let runtime = tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()?;
    let mut stdin = io::stdin().lock();
    let mut stdout = io::stdout().lock();
    let mut line = Vec::new();
    loop {
        line.clear();
        if (&mut stdin)
            .take(protocol::FRAME_LIMIT as u64 + 1)
            .read_until(b'\n', &mut line)?
            == 0
        {
            break;
        }
        if line.len() > protocol::FRAME_LIMIT {
            return Err("MCP frame too large".into());
        }
        if line.iter().all(u8::is_ascii_whitespace) {
            continue;
        }
        let reply = match serde_json::from_slice(&line) {
            Ok(frame) => respond(frame, &runtime, &endpoint),
            Err(_) => Some(rpc_error(Value::Null, -32700, "Invalid JSON")),
        };
        if let Some(reply) = reply {
            serde_json::to_writer(&mut stdout, &reply)?;
            stdout.write_all(b"\n")?;
            stdout.flush()?;
        }
    }
    Ok(())
}
