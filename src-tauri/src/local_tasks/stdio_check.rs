use std::{path::Path, process::Stdio, time::Duration};

use serde_json::{json, Value};
use tokio::io::{AsyncBufRead, AsyncWrite, AsyncWriteExt, BufReader};
use tokio::process::Command;
use tokio::time::timeout;

use super::protocol;

const FAILED: &str = "TASK_MCP_TEST_FAILED";

pub(super) fn environment<'a>(id: &'a str, token: &'a str) -> [(&'static str, &'a str); 2] {
    [(protocol::PIPE_ENV, id), (protocol::TOKEN_ENV, token)]
}

pub(super) async fn test_connection(exe: &Path, id: &str, token: &str) -> Result<(), String> {
    if token.len() != 64 || !token.bytes().all(|byte| byte.is_ascii_hexdigit()) {
        return Err("TASK_UNAUTHORIZED".into());
    }
    let mut command = Command::new(exe);
    crate::engine::hide_console(&mut command);
    let mut child = command
        .envs(environment(id, token))
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .kill_on_drop(true)
        .spawn()
        .map_err(|_| FAILED)?;
    let stdin = child.stdin.take().ok_or(FAILED)?;
    let stdout = child.stdout.take().ok_or(FAILED)?;
    timeout(Duration::from_secs(10), handshake(stdin, BufReader::new(stdout)))
        .await.map_err(|_| "TASK_MCP_TIMEOUT")??;
    let exit = timeout(Duration::from_secs(1), child.wait())
        .await.map_err(|_| FAILED)?.map_err(|_| FAILED)?;
    if !exit.success() {
        return Err(FAILED.into());
    }
    Ok(())
}

async fn send(writer: &mut (impl AsyncWrite + Unpin), frame: Value) -> Result<(), &'static str> {
    let mut line = serde_json::to_vec(&frame).map_err(|_| FAILED)?;
    line.push(b'\n');
    writer.write_all(&line).await.map_err(|_| FAILED)?;
    writer.flush().await.map_err(|_| FAILED)
}

async fn result(reader: &mut (impl AsyncBufRead + Unpin), id: u32) -> Result<Value, &'static str> {
    let frame = protocol::frame(reader).await.ok_or(FAILED)?;
    let reply: Value = serde_json::from_slice(&frame).map_err(|_| FAILED)?;
    if reply["jsonrpc"] != "2.0" || reply["id"] != id {
        return Err(FAILED);
    }
    if let Some(error) = reply.get("error") {
        return Err(match error["data"]["reason"].as_str() {
            Some("TASK_UNAUTHORIZED") => "TASK_UNAUTHORIZED",
            Some("TASK_MCP_HOST_UNAVAILABLE") => "TASK_MCP_HOST_UNAVAILABLE",
            Some("TASK_MCP_HELPER_VERSION_MISMATCH") => "TASK_MCP_HELPER_VERSION_MISMATCH",
            Some("TASK_MCP_TIMEOUT") => "TASK_MCP_TIMEOUT",
            _ => FAILED,
        });
    }
    reply.get("result").cloned().ok_or(FAILED)
}

async fn handshake(mut writer: impl AsyncWrite + Unpin, mut reader: impl AsyncBufRead + Unpin) -> Result<(), &'static str> {
    let version = protocol::MCP_VERSIONS[0];
    send(&mut writer, json!({"jsonrpc":"2.0","id":1,"method":"initialize","params":{
        "protocolVersion":version,"capabilities":{},"clientInfo":{"name":"ccgui-connection-test","version":"1"}
    }})).await?;
    let hello = result(&mut reader, 1).await?;
    if hello["serverInfo"]["name"] != "ccgui-tasks" || hello["protocolVersion"] != version {
        return Err("TASK_MCP_HELPER_VERSION_MISMATCH");
    }
    send(&mut writer, json!({"jsonrpc":"2.0","method":"notifications/initialized"})).await?;
    send(&mut writer, json!({"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}})).await?;
    if result(&mut reader, 2).await?["tools"] != protocol::tools()["tools"] {
        return Err("TASK_MCP_HELPER_VERSION_MISMATCH");
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use tokio::io::{duplex, split};

    #[tokio::test]
    async fn helper_probe_only_uses_discovery_and_preserves_authentication_errors() {
        for allow_access in [true, false] {
            let (client, helper) = duplex(16_384);
            let (client_output, client_input) = split(client);
            let (helper_input, mut helper_output) = split(helper);
            let helper = tokio::spawn(async move {
                let mut reader = BufReader::new(helper_input);
                let first: Value = serde_json::from_slice(&protocol::frame(&mut reader).await.unwrap()).unwrap();
                assert_eq!(first["method"], "initialize");
                if !allow_access {
                    send(&mut helper_output, json!({"jsonrpc":"2.0","id":1,"error":{
                        "code":-32000,"message":"Invalid token","data":{"reason":"TASK_UNAUTHORIZED"}
                    }})).await.unwrap();
                    return;
                }
                send(&mut helper_output, json!({"jsonrpc":"2.0","id":1,"result":protocol::initialize(&first["params"])})).await.unwrap();
                let ready: Value = serde_json::from_slice(&protocol::frame(&mut reader).await.unwrap()).unwrap();
                assert_eq!(ready["method"], "notifications/initialized");
                let list: Value = serde_json::from_slice(&protocol::frame(&mut reader).await.unwrap()).unwrap();
                assert_eq!(list["method"], "tools/list");
                send(&mut helper_output, json!({"jsonrpc":"2.0","id":2,"result":protocol::tools()})).await.unwrap();
                assert!(protocol::frame(&mut reader).await.is_none());
            });
            let outcome = timeout(Duration::from_secs(2), handshake(client_input, BufReader::new(client_output))).await.unwrap();
            assert_eq!(outcome, if allow_access { Ok(()) } else { Err("TASK_UNAUTHORIZED") });
            timeout(Duration::from_secs(2), helper).await.unwrap().unwrap();
        }
    }
}
