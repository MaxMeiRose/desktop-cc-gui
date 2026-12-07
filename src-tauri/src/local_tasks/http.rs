use std::future::Future;
use std::io::Write;
use std::net::{Ipv4Addr, TcpListener};
use std::sync::Mutex;
use std::time::Duration;

use axum::body::Bytes;
use axum::extract::{DefaultBodyLimit, State};
use axum::http::{header, HeaderMap, HeaderValue, StatusCode};
use axum::response::{IntoResponse, Response};
use axum::{routing::post, Json, Router};
use serde_json::{json, Value};
use tauri::{AppHandle, Manager};
use tokio::sync::oneshot;

use super::{dispatch, http_access, policy, protocol, state};
use crate::AppState;

const MCP_PATH: &str = "/mcp";
const PORT_UNAVAILABLE: &str = "TASK_HTTP_PORT_UNAVAILABLE";

struct Service {
    live: Mutex<Option<Running>>,
    startup_error: Option<String>,
}

struct Running {
    port: u16,
    shutdown: oneshot::Sender<()>,
}

#[derive(Clone)]
struct Endpoint {
    app: AppHandle,
    port: u16,
}

fn running(service: &Option<Running>) -> Option<u16> {
    service
        .as_ref()
        .filter(|live| !live.shutdown.is_closed())
        .map(|live| live.port)
}

fn bind(port: u16) -> Result<TcpListener, String> {
    let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, port)).map_err(|_| PORT_UNAVAILABLE)?;
    listener
        .set_nonblocking(true)
        .map_err(|_| PORT_UNAVAILABLE)?;
    Ok(listener)
}

fn serve(app: &AppHandle, port: u16, listener: TcpListener) -> Running {
    let (shutdown, stopped) = oneshot::channel();
    let routes = Router::new()
        .route(MCP_PATH, post(mcp))
        .layer(DefaultBodyLimit::max(protocol::FRAME_LIMIT))
        .with_state(Endpoint {
            app: app.clone(),
            port,
        });
    tauri::async_runtime::spawn(async move {
        let Ok(listener) = tokio::net::TcpListener::from_std(listener) else {
            return;
        };
        let _ = axum::serve(listener, routes)
            .with_graceful_shutdown(async {
                let _ = stopped.await;
            })
            .await;
    });
    Running { port, shutdown }
}

pub(super) fn init(app: &AppHandle, startup_error: Option<String>) {
    let ready = startup_error.is_none();
    app.manage(Service { live: Mutex::new(None), startup_error });
    if !ready {
        return;
    }
    let db = &app.state::<AppState>().db;
    if let Ok((true, port)) = state::connection(db).and_then(|conn| http_access::settings(&conn)) {
        if let Ok(listener) = bind(port) {
            if let Ok(mut service) = app.state::<Service>().live.lock() {
                *service = Some(serve(app, port, listener));
            }
        }
    }
}

fn status(app: &AppHandle, live: &Option<Running>, startup_error: Option<&str>) -> Result<Value, String> {
    let db = &app.state::<AppState>().db;
    let conn = state::connection(db)?;
    let (enabled, port) = http_access::settings(&conn)?;
    let running = enabled && running(live) == Some(port);
    Ok(
        json!({"enabled":enabled,"port":port,"running":running,"clients":http_access::clients(&conn)?,
        "error":startup_error.or_else(|| (enabled && !running).then_some(PORT_UNAVAILABLE))}),
    )
}

#[tauri::command]
pub(crate) fn local_tasks_http_settings(app: AppHandle) -> Result<Value, String> {
    let service = app.state::<Service>();
    let live = service.live.lock().map_err(|_| "TASK_HTTP_UNAVAILABLE")?;
    status(&app, &live, service.startup_error.as_deref())
}

#[tauri::command]
pub(crate) fn local_tasks_http_set(
    app: AppHandle,
    enabled: bool,
    port: u16,
) -> Result<Value, String> {
    if port < 1024 {
        return Err("TASK_HTTP_INVALID_PORT".into());
    }
    let service = app.state::<Service>();
    if enabled {
        if let Some(error) = &service.startup_error {
            return Err(error.clone());
        }
    }
    let mut live = service.live.lock().map_err(|_| "TASK_HTTP_UNAVAILABLE")?;
    let listener = {
        let db = &app.state::<AppState>().db;
        let conn = state::connection(db)?;
        if enabled && policy::read(&conn)?.is_none() {
            return Err("TASK_POLICY_REQUIRED".into());
        }
        let listener = (enabled && running(&live) != Some(port))
            .then(|| bind(port))
            .transpose()?;
        http_access::set(&conn, enabled, port)?;
        listener
    };
    if let Some(listener) = listener {
        *live = Some(serve(&app, port, listener));
    } else if !enabled {
        *live = None;
    }
    status(&app, &live, service.startup_error.as_deref())
}

#[tauri::command]
pub(crate) fn local_tasks_http_issue(
    state: tauri::State<'_, AppState>,
    label: String,
    replace_id: Option<String>,
) -> Result<Value, String> {
    let conn = state::connection(&state.db)?;
    let (client, token) = http_access::issue(&conn, &label, replace_id.as_deref())?;
    Ok(json!({"client":client,"token":token}))
}

#[tauri::command]
pub(crate) fn local_tasks_http_revoke(
    state: tauri::State<'_, AppState>,
    id: String,
) -> Result<(), String> {
    let conn = state::connection(&state.db)?;
    http_access::revoke(&conn, &id)
}

fn header_value<'a>(headers: &'a HeaderMap, name: &str) -> Option<&'a str> {
    headers.get(name).and_then(|value| value.to_str().ok())
}

fn validate_headers(headers: &HeaderMap, port: u16) -> Result<(), StatusCode> {
    let host = format!("127.0.0.1:{port}");
    if header_value(headers, "host") != Some(host.as_str())
        || (headers.contains_key(header::ORIGIN)
            && header_value(headers, "origin") != Some(format!("http://{host}").as_str()))
    {
        return Err(StatusCode::FORBIDDEN);
    }
    if header_value(headers, "content-type")
        .and_then(|value| value.split(';').next())
        .map(str::trim)
        != Some("application/json")
    {
        return Err(StatusCode::UNSUPPORTED_MEDIA_TYPE);
    }
    if header_value(headers, "accept").is_some_and(|accept| {
        !accept.split(',').any(|value| {
            matches!(
                value.split(';').next().map(str::trim),
                Some("application/json" | "application/*" | "*/*")
            )
        })
    }) {
        return Err(StatusCode::NOT_ACCEPTABLE);
    }
    if headers.contains_key("mcp-protocol-version")
        && !header_value(headers, "mcp-protocol-version")
            .is_some_and(|version| protocol::MCP_VERSIONS[..3].contains(&version))
    {
        return Err(StatusCode::BAD_REQUEST);
    }
    Ok(())
}

fn bearer(headers: &HeaderMap) -> Option<&str> {
    let (scheme, token) = header_value(headers, "authorization")?.split_once(' ')?;
    scheme.eq_ignore_ascii_case("bearer").then_some(token)
}

async fn mcp(State(endpoint): State<Endpoint>, headers: HeaderMap, bytes: Bytes) -> Response {
    handle_http(
        endpoint.port,
        &headers,
        &bytes,
        |token| state::authenticate_http(&endpoint.app.state::<AppState>().db, token).is_ok(),
        |token, tool| dispatch(&endpoint.app, protocol::Envelope { token, tool }),
    )
    .await
}

async fn handle_http<F>(
    port: u16,
    headers: &HeaderMap,
    body: &[u8],
    authorized: impl FnOnce(&str) -> bool,
    call: impl FnOnce(String, protocol::Tool) -> F,
) -> Response
where
    F: Future<Output = protocol::Reply>,
{
    if let Err(status) = validate_headers(headers, port) {
        return status.into_response();
    }
    let Some(token) = bearer(headers).filter(|token| authorized(token)) else {
        return (
            StatusCode::UNAUTHORIZED,
            [
                (header::WWW_AUTHENTICATE, "Bearer"),
                (header::CACHE_CONTROL, "no-store"),
            ],
        )
            .into_response();
    };
    let mut response = respond(body, |tool| call(token.to_string(), tool)).await;
    response
        .headers_mut()
        .insert(header::CACHE_CONTROL, HeaderValue::from_static("no-store"));
    response
}

fn rpc_error(id: Value, code: i64, message: &str) -> Response {
    Json(json!({"jsonrpc":"2.0","id":id,"error":{"code":code,"message":message}})).into_response()
}

async fn respond<F>(body: &[u8], call: impl FnOnce(protocol::Tool) -> F) -> Response
where
    F: Future<Output = protocol::Reply>,
{
    let Ok(frame) = serde_json::from_slice::<Value>(body) else {
        return rpc_error(Value::Null, -32700, "Parse error");
    };
    let method = frame["method"].as_str();
    if frame["jsonrpc"].as_str() != Some("2.0") || method.is_none() {
        return rpc_error(Value::Null, -32600, "Invalid request");
    }
    let Some(id) = frame.get("id").cloned() else {
        return StatusCode::ACCEPTED.into_response();
    };
    if !id.is_string() && !(id.is_i64() || id.is_u64()) {
        return rpc_error(Value::Null, -32600, "Invalid request ID");
    }
    let result = match method {
        Some("initialize") => {
            let mut result = protocol::initialize(&frame["params"]);
            if result["protocolVersion"] == "2024-11-05" {
                result["protocolVersion"] = json!(protocol::MCP_VERSIONS[0]);
            }
            result
        }
        Some("ping") => json!({}),
        Some("tools/list") => protocol::tools(),
        Some("tools/call") => protocol::tool_result(match protocol::parse_tool(&frame["params"]) {
            Ok(tool) => call(tool).await,
            Err(error) => Err(error),
        }),
        _ => return rpc_error(id, -32601, "Method not found"),
    };
    Json(json!({"jsonrpc":"2.0","id":id,"result":result})).into_response()
}

#[tauri::command]
pub(crate) async fn local_tasks_http_test(app: AppHandle, token: String) -> Result<(), String> {
    let port = {
        let service = app.state::<Service>();
        let live = service.live.lock().map_err(|_| "TASK_HTTP_UNAVAILABLE")?;
        running(&live).ok_or("TASK_HTTP_UNAVAILABLE")?
    };
    state::authenticate_http(&app.state::<AppState>().db, &token)?;
    let failed = "TASK_HTTP_TEST_FAILED";
    let client = reqwest::Client::builder()
        .no_proxy()
        .redirect(reqwest::redirect::Policy::none())
        .timeout(Duration::from_secs(4))
        .build()
        .map_err(|_| failed)?;
    let addr = format!("http://127.0.0.1:{port}{MCP_PATH}");
    let rpc = |method, params| {
        client
            .post(&addr)
            .bearer_auth(&token)
            .header(header::ACCEPT, "application/json, text/event-stream")
            .header("MCP-Protocol-Version", protocol::MCP_VERSIONS[0])
            .json(&json!({"jsonrpc":"2.0","id":1,"method":method,"params":params}))
    };
    let result = rpc(
        "initialize",
        json!({"protocolVersion":protocol::MCP_VERSIONS[0],"capabilities":{},
        "clientInfo":{"name":"ccgui-connection-test","version":"1"}}),
    )
    .send()
    .await
    .map_err(|_| failed)?
    .error_for_status()
    .map_err(|_| failed)?
    .json::<Value>()
    .await
    .map_err(|_| failed)?;
    if result["result"]["serverInfo"]["name"] != "ccgui-tasks" {
        return Err(failed.into());
    }
    let tools = rpc("tools/list", json!({}))
        .send()
        .await
        .map_err(|_| failed)?
        .error_for_status()
        .map_err(|_| failed)?
        .json::<Value>()
        .await
        .map_err(|_| failed)?;
    if tools["result"]["tools"] != protocol::tools()["tools"] {
        return Err(failed.into());
    }
    Ok(())
}

#[tauri::command]
pub(crate) async fn local_tasks_export_skill(
    app: AppHandle,
    title: String,
) -> Result<Option<String>, String> {
    use tauri_plugin_dialog::DialogExt;
    let failed = "TASK_SKILL_EXPORT_FAILED";
    let (send, receive) = oneshot::channel();
    app.dialog()
        .file()
        .set_title(title)
        .pick_folder(move |chosen| {
            let _ = send.send(chosen);
        });
    let Some(chosen) = receive.await.map_err(|_| failed)? else {
        return Ok(None);
    };
    let folder = chosen.into_path().map_err(|_| failed)?.join("ccgui-tasks");
    std::fs::create_dir(&folder).map_err(|error| {
        if error.kind() == std::io::ErrorKind::AlreadyExists {
            "TASK_SKILL_EXISTS"
        } else {
            failed
        }
    })?;
    let file = folder.join("SKILL.md");
    std::fs::OpenOptions::new()
        .write(true)
        .create_new(true)
        .open(&file)
        .map_err(|_| failed)?
        .write_all(include_bytes!(
            "../../resources/skills/ccgui-tasks/SKILL.md"
        ))
        .map_err(|_| failed)?;
    Ok(Some(file.to_string_lossy().into_owned()))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn local_tasks_http_listener_authenticates_discovery_and_dispatches_four_shared_tools() {
        let listener = bind(0).unwrap();
        let address = listener.local_addr().unwrap();
        assert!(address.ip().is_loopback());
        assert!(bind(address.port()).is_err());
        let listener = tokio::net::TcpListener::from_std(listener).unwrap();
        let router = Router::new()
            .route(
                MCP_PATH,
                post(move |headers: HeaderMap, body: Bytes| async move {
                    handle_http(
                        address.port(),
                        &headers,
                        &body,
                        |token| token == "test-token",
                        |_, tool| async move {
                            match tool {
                                protocol::Tool::Get { task_id, .. } => {
                                    Ok(json!({"task_id": task_id, "result": "中文内容"}))
                                }
                                _ => Err("UNEXPECTED_TOOL".into()),
                            }
                        },
                    )
                    .await
                }),
            )
            .layer(DefaultBodyLimit::max(protocol::FRAME_LIMIT));
        let server = tokio::spawn(async move { axum::serve(listener, router).await.unwrap() });
        let client = reqwest::Client::builder()
            .no_proxy()
            .timeout(Duration::from_secs(3))
            .build()
            .unwrap();
        let url = format!("http://{address}{MCP_PATH}");
        let request = |id, method, params| {
            client
                .post(&url)
                .header(header::ACCEPT, "application/json, text/event-stream")
                .json(&json!({"jsonrpc":"2.0", "id":id, "method":method, "params":params}))
        };
        assert_eq!(
            request(1, "initialize", json!({}))
                .send()
                .await
                .unwrap()
                .status(),
            StatusCode::UNAUTHORIZED
        );
        assert_eq!(
            request(1, "tools/list", json!({}))
                .bearer_auth("incorrect")
                .send()
                .await
                .unwrap()
                .status(),
            StatusCode::UNAUTHORIZED
        );
        assert_eq!(
            request(1, "tools/list", json!({}))
                .bearer_auth("test-token")
                .header(header::ORIGIN, "http://untrusted.invalid")
                .send()
                .await
                .unwrap()
                .status(),
            StatusCode::FORBIDDEN
        );
        assert_eq!(
            request(1, "tools/list", json!({}))
                .bearer_auth("test-token")
                .header(header::HOST, "other.invalid")
                .send()
                .await
                .unwrap()
                .status(),
            StatusCode::FORBIDDEN
        );
        let hello = request(1, "initialize", json!({"protocolVersion":"2025-06-18"}))
            .bearer_auth("test-token")
            .send()
            .await
            .unwrap()
            .json::<Value>()
            .await
            .unwrap();
        assert_eq!(hello["result"]["protocolVersion"], "2025-06-18");
        assert_eq!(hello["result"]["serverInfo"]["name"], "ccgui-tasks");
        assert_eq!(
            client
                .post(&url)
                .bearer_auth("test-token")
                .json(&json!({"jsonrpc":"2.0","method":"notifications/initialized"}))
                .send()
                .await
                .unwrap()
                .status(),
            StatusCode::ACCEPTED
        );
        let tools = request(2, "tools/list", json!({}))
            .bearer_auth("test-token")
            .header("MCP-Protocol-Version", "2025-06-18")
            .send()
            .await
            .unwrap()
            .json::<Value>()
            .await
            .unwrap();
        assert_eq!(tools["result"], protocol::tools());
        assert_eq!(tools["result"]["tools"].as_array().unwrap().len(), 4);
        let result = request(
            3,
            "tools/call",
            json!({"name":"ccgui_task_get","arguments":{"task_id":"task-1"}}),
        )
        .bearer_auth("test-token")
        .send()
        .await
        .unwrap()
        .json::<Value>()
        .await
        .unwrap();
        assert_eq!(
            result["result"]["structuredContent"],
            json!({"task_id":"task-1","result":"中文内容"})
        );
        assert_eq!(
            client.get(&url).send().await.unwrap().status(),
            StatusCode::METHOD_NOT_ALLOWED
        );
        assert_eq!(
            client
                .post(&url)
                .bearer_auth("test-token")
                .header(header::CONTENT_TYPE, "application/json")
                .body(vec![b' '; protocol::FRAME_LIMIT + 1])
                .send()
                .await
                .unwrap()
                .status(),
            StatusCode::PAYLOAD_TOO_LARGE
        );
        server.abort();
    }
}
