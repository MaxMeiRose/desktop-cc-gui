mod http_access;
#[cfg(windows)]
pub(crate) mod http;
pub(crate) mod policy;
#[cfg(windows)]
mod protocol;
pub(crate) mod state;
#[cfg(windows)]
mod stdio_check;
#[cfg(windows)]
mod windows_pipe;

use std::sync::{Arc, Mutex};

use serde::Deserialize;
use serde_json::{json, Value};
use tauri::Manager;

use crate::chat_session::{self, Interrupt, Turn};
use crate::db::Db;
use crate::engine::{PromptContribution, SendResult};
use crate::event_sink::{Emit, EventSink, ENGINE_EVENT_NAME};
use crate::AppState;
use state::{Controller, RunPermit, Task};

const CHANGED: &str = "local-tasks://changed";
#[cfg(windows)]
const RESULT_PAGE_BYTES: usize = 16 * 1024;

#[derive(Default)]
struct ObservedTurn {
    session_id: Option<String>,
    prompt: Option<String>,
    started_at: u64,
    result: String,
    waiting_for: std::collections::HashSet<String>,
}

struct TaskEmitter {
    db: Arc<Db>,
    target: Arc<dyn Emit>,
    run_id: String,
    task_id: String,
    engine: String,
    workspace: String,
    bot: bool,
    view: Mutex<ObservedTurn>,
}

fn public_error<'a>(text: &'a str, fallback: &'static str) -> &'a str {
    text.lines()
        .next()
        .filter(|code| {
            code.starts_with("TASK_")
                && code.len() <= 128
                && code
                    .bytes()
                    .all(|byte| byte.is_ascii_uppercase() || byte == b'_')
        })
        .unwrap_or(fallback)
}

impl Drop for TaskEmitter {
    fn drop(&mut self) {
        if let Ok(view) = self.view.get_mut() {
            if matches!(
                state::finish(&self.db, &self.run_id, true, &view.result),
                Ok(true)
            ) {
                notify(self.target.as_ref());
            }
        }
    }
}

impl Emit for TaskEmitter {
    fn emit_json(&self, name: &str, raw_json: &str) {
        if name != ENGINE_EVENT_NAME {
            self.target.emit_json(name, raw_json);
            return;
        }
        let Ok(events) = serde_json::from_str::<Vec<Value>>(raw_json) else {
            return;
        };
        let Ok(mut view) = self.view.lock() else {
            return;
        };
        let mut output = Vec::with_capacity(events.len() + 1);
        let mut changed = false;
        for mut event in events {
            if event["runId"].as_str() != Some(self.run_id.as_str())
                || event["engine"].as_str() != Some(self.engine.as_str())
            {
                continue;
            }
            if let Some(session_id) = event["sessionId"].as_str() {
                if view
                    .session_id
                    .as_deref()
                    .is_some_and(|saved| saved != session_id)
                {
                    continue;
                }
                if view.session_id.is_none() {
                    if !matches!(state::bind(&self.db, &self.run_id, session_id), Ok(true)) {
                        continue;
                    }
                    view.session_id = Some(session_id.to_string());
                    changed = true;
                }
            }
            let kind = event["kind"].as_str().unwrap_or_default();
            let data = &event["data"];
            match kind {
                "delta" => {
                    if let Some(text) = data.as_str() {
                        view.result.push_str(text);
                    }
                }
                "message" if data["role"].as_str() == Some("assistant") => {
                    if let Some(text) = data["text"].as_str() {
                        if !view.result.is_empty() {
                            view.result.push_str("\n\n");
                        }
                        view.result.push_str(text);
                    }
                }
                "question" => {
                    if let Some(id) = data["requestId"].as_str() {
                        view.waiting_for.insert(id.to_string());
                    }
                    changed |= state::waiting(&self.db, &self.run_id, true).unwrap_or(false);
                }
                "question_settled" => {
                    if let Some(id) = data["requestId"].as_str() {
                        view.waiting_for.remove(id);
                    }
                    if view.waiting_for.is_empty() {
                        changed |= state::waiting(&self.db, &self.run_id, false).unwrap_or(false);
                    }
                }
                "model" => {
                    if let Some(model) = data
                        .as_str()
                        .filter(|model| !model.trim().is_empty() && model.len() <= 256)
                    {
                        changed |=
                            state::report_model(&self.db, &self.run_id, model).unwrap_or(false);
                    }
                }
                "done" | "error" => {
                    let result = if kind == "error" && view.result.is_empty() {
                        public_error(data.as_str().unwrap_or_default(), "TASK_ENGINE_FAILED")
                    } else {
                        &view.result
                    };
                    changed |= state::finish(&self.db, &self.run_id, kind == "error", result)
                        .unwrap_or(false);
                }
                _ => {}
            }
            if let Some(session_id) = view.session_id.clone() {
                if let Some(prompt) = view.prompt.take() {
                    output.push(json!({
                        "runId": self.run_id, "sessionId": session_id, "engine": self.engine,
                        "seq": 0, "kind": "local_task_prompt", "data": prompt,
                        "localTaskId": self.task_id, "workspacePath": self.workspace,
                        "localTaskBot": true, "ts": if view.started_at > 0 { json!(view.started_at) } else { event["ts"].clone() },
                    }));
                }
                if kind != "session" {
                    event["localTaskId"] = json!(self.task_id);
                    event["workspacePath"] = json!(self.workspace);
                    event["sessionId"] = json!(session_id);
                    event["localTaskBot"] = json!(self.bot);
                    output.push(event);
                }
            }
        }
        if changed {
            self.target.emit_json(CHANGED, "null");
        }
        if !output.is_empty() {
            self.target
                .emit_json(name, &Value::Array(output).to_string());
        }
    }
}

fn notify(target: &dyn Emit) {
    target.emit_json(CHANGED, "null");
}

#[derive(Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct TurnOptions {
    pub prompt_contributions: Option<Vec<PromptContribution>>,
    pub image_paths: Option<Vec<String>>,
    pub effort: Option<String>,
    pub permission: Option<String>,
}

async fn launch(
    app: &tauri::AppHandle,
    permit: RunPermit,
    prompt: String,
    options: TurnOptions,
) -> Result<SendResult, String> {
    let state = app.state::<AppState>();
    let bot = permit.controller == Controller::Bot;
    let target: Arc<dyn Emit> = state.emitters.clone();
    let emitter = Arc::new(TaskEmitter {
        db: Arc::clone(&state.db),
        target: Arc::clone(&target),
        run_id: permit.run_id.clone(),
        task_id: permit.task.id.clone(),
        engine: permit.task.engine.clone(),
        workspace: permit.task.workspace.clone(),
        bot,
        view: Mutex::new(ObservedTurn {
            session_id: permit.task.session_id.clone(),
            prompt: bot.then(|| prompt.clone()),
            started_at: std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .map_or(0, |elapsed| elapsed.as_millis() as u64),
            ..ObservedTurn::default()
        }),
    });
    let sink = EventSink::new_ordered(emitter.clone());
    let run_id = permit.run_id.clone();
    let result = chat_session::send(&state, Turn::Managed { prompt, options, permit, sink }).await;
    if result.is_err() {
        let message = public_error(
            result.as_ref().err().map_or("", String::as_str),
            "TASK_START_FAILED",
        );
        let _ = state::finish(&state.db, &run_id, true, message);
    }
    notify(target.as_ref());
    result
}

async fn stop(app: &tauri::AppHandle, run_id: Option<String>, task: Task) -> Result<Task, String> {
    notify(app);
    if let Some(run_id) = run_id {
        let state = app.state::<AppState>();
        let found = chat_session::interrupt(&state, Interrupt::ManagedRun(run_id.clone())).await?;
        if !found && state::finish(&app.state::<AppState>().db, &run_id, false, "")? {
            notify(app);
        }
    }
    state::get(&app.state::<AppState>().db, &task.id)
}

#[cfg(windows)]
fn bot_snapshot(
    task: Task,
    offset: Option<u64>,
    expected_run: Option<&str>,
) -> Result<Value, String> {
    let bot_has_control = task.controller == Controller::Bot;
    let result_run = task
        .result_run_id
        .as_deref()
        .filter(|_| bot_has_control && task.run_id.is_none());
    let start = usize::try_from(offset.unwrap_or_default()).map_err(|_| "INVALID_RESULT_OFFSET")?;
    if (expected_run.is_some() && expected_run != result_run)
        || (start > 0 && expected_run.is_none())
    {
        return Err("TASK_RESULT_CHANGED".into());
    }
    let result = task.result.as_deref().filter(|_| result_run.is_some());
    let (page, next_offset) = if let Some(text) = result {
        if start > text.len() || !text.is_char_boundary(start) {
            return Err("INVALID_RESULT_OFFSET".into());
        }
        let mut end = (start + RESULT_PAGE_BYTES).min(text.len());
        while !text.is_char_boundary(end) {
            end -= 1;
        }
        (Some(&text[start..end]), (end < text.len()).then_some(end))
    } else {
        if start > 0 {
            return Err("INVALID_RESULT_OFFSET".into());
        }
        (None, None)
    };
    Ok(json!({
        "task_id": task.id, "session_id": task.session_id, "controller": task.controller, "workspace": task.workspace,
        "engine": task.engine, "provider_id": task.provider_id, "model": task.reported_model.as_ref().or(task.model.as_ref()),
        "revision": task.revision, "status": task.status, "run_owner": task.run_owner,
        "can_continue": bot_has_control && task.run_id.is_none(),
        "result": page, "result_run_id": result_run, "next_result_offset": next_offset,
    }))
}

#[cfg(windows)]
fn select_task(engine: &str, model: Option<&str>) -> Result<state::Selection, String> {
    let current = crate::config::task_provider_id(engine)?;
    let provider_id = if policy::native_channels(engine) { crate::config::LOCAL_PROVIDER_ID.into() } else { current };
    let settings = crate::settings::read_settings().unwrap_or_default();
    let bin = crate::engine::engine_bin(&settings, engine);
    if !std::path::Path::new(&bin).is_file() {
        return Err("TASK_ENGINE_NOT_INSTALLED".into());
    }
    Ok(state::Selection {
        provider_id,
        model: model.map(str::to_string).or_else(|| {
            settings
                .default_models
                .get(engine)
                .cloned()
                .filter(|model| !model.trim().is_empty())
        }),
    })
}

#[cfg(windows)]
async fn dispatch(app: &tauri::AppHandle, envelope: protocol::Envelope) -> Result<Value, String> {
    use protocol::Tool;
    let db = &app.state::<AppState>().db;
    let token = &envelope.token;
    let changes = match envelope.tool {
        Tool::CheckAccess => {
            state::authenticate_stdio(db, token)?;
            return Ok(json!({}));
        }
        Tool::Get {
            task_id,
            result_offset,
            result_run_id,
        } => {
            return bot_snapshot(
                state::bot_get(db, token, &task_id)?,
                result_offset,
                result_run_id.as_deref(),
            );
        }
        Tool::Interrupt { task_id, revision } => {
            let (task, run_id) = state::interrupt(db, Some(token), &task_id, revision)?;
            return bot_snapshot(stop(app, run_id, task).await?, None, None);
        }
        Tool::Create {
            engine,
            request_id,
            title,
            prompt,
            model,
            workspace,
            channel,
        } => (
            state::bot_prepare(
                db,
                token,
                state::Target::Create {
                    engine: engine.as_str(),
                    model: model.as_deref(),
                    workspace: workspace.as_deref(),
                    channel: channel.as_deref(),
                },
                &request_id,
                title.as_deref().unwrap_or(""),
                &prompt,
                select_task,
            )?,
            prompt,
        ),
        Tool::Continue {
            task_id,
            revision,
            request_id,
            prompt,
        } => (
            state::bot_prepare(
                db,
                token,
                state::Target::Continue {
                    task_id: &task_id,
                    revision,
                },
                &request_id,
                "",
                &prompt,
                select_task,
            )?,
            prompt,
        ),
    };
    let ((task, permit), prompt) = changes;
    if let Some(permit) = permit {
        notify(app);
        let app = app.clone();
        tauri::async_runtime::spawn(async move {
            let _ = launch(&app, permit, prompt, TurnOptions::default()).await;
        });
    }
    bot_snapshot(task, None, None)
}

#[cfg(windows)]
struct TaskHost {
    _lock: std::fs::File,
}

#[cfg(windows)]
fn recover_task_host(db: &Db, path: &std::path::Path) -> Result<std::fs::File, String> {
    let lock = std::fs::OpenOptions::new()
        .read(true)
        .write(true)
        .create(true)
        .truncate(false)
        .open(path)
        .map_err(|_| "TASK_STORAGE_ERROR")?;
    lock.try_lock().map_err(|_| "TASK_HOST_IN_USE")?;
    state::recover(db)?;
    Ok(lock)
}

pub(crate) fn init(app: &tauri::AppHandle) {
    #[cfg(windows)]
    {
        let recovery = recover_task_host(
            &app.state::<AppState>().db,
            &crate::paths::db_path().with_file_name("local-tasks.lock"),
        ).map(|lock| { app.manage(TaskHost { _lock: lock }); });
        if let Err(error) = &recovery {
            eprintln!("[local-tasks] {error}");
        } else if let Err(error) = windows_pipe::start(app) {
            eprintln!("[local-tasks] {error}");
        }
        http::init(app, recovery.err());
    }
    #[cfg(not(windows))]
    let _ = app;
}

#[tauri::command]
pub(crate) fn local_tasks_list(state: tauri::State<'_, AppState>) -> Result<Vec<Task>, String> {
    state::list(&state.db)
}

#[cfg(windows)]
fn mcp_endpoint(app: &tauri::AppHandle) -> Result<(String, std::path::PathBuf), String> {
    let id = windows_pipe::available_id(app)?;
    let exe = std::env::current_exe()
        .map_err(|_| "TASK_MCP_HELPER_MISSING".to_string())?
        .with_file_name("ccgui-task-mcp.exe");
    if !exe.is_file() {
        return Err("TASK_MCP_HELPER_MISSING".into());
    }
    Ok((id, exe))
}

#[tauri::command]
pub(crate) fn local_tasks_mcp_settings(app: tauri::AppHandle) -> Result<Value, String> {
    #[cfg(windows)]
    {
        let state = app.state::<AppState>();
        let (policy, fingerprint) = state::access_settings(&state.db)?
            .map_or((None, None), |(policy, hash)| (Some(policy), hash));
        let config = crate::config::read_config()?;
        let mut channels = std::collections::BTreeMap::new();
        for engine in protocol::Engine::ALL.map(protocol::Engine::as_str) {
            if policy::native_channels(engine) {
                continue;
            }
            let section = config.section(engine).expect("supported CLI section");
            let options: Vec<_> = section.providers.iter().map(|(id, value)| {
                json!({ "id": id, "name": value["name"].as_str().unwrap_or(id) })
            }).collect();
            channels.insert(engine, options);
        }
        let pipe_id = windows_pipe::available_id(&app).ok();
        let endpoint = mcp_endpoint(&app);
        let workspace_ids = state::workspace_ids(&state.db)?;
        let legacy_enabled = state::legacy_enabled(&state.db)?;
        Ok(json!({
            "policy": policy, "fingerprint": fingerprint, "legacyEnabled": legacy_enabled,
            "address": pipe_id.as_deref().and_then(|id| protocol::address(id).ok()), "pipeId": pipe_id,
            "helper": endpoint.as_ref().ok().map(|(_, exe)| exe),
            "serviceError": endpoint.err(), "channels": channels, "workspaceIds": workspace_ids,
        }))
    }
    #[cfg(not(windows))]
    {
        let _ = app;
        Err("TASK_MCP_WINDOWS_ONLY".into())
    }
}

#[tauri::command]
pub(crate) fn local_tasks_mcp_save(state: tauri::State<'_, AppState>, policy: policy::Policy) -> Result<(), String> {
    if !cfg!(windows) {
        return Err("TASK_MCP_WINDOWS_ONLY".into());
    }
    let config = crate::config::read_config()?;
    for (engine, channels) in &policy.engines {
        if !policy::native_channels(engine) {
            let section = config.section(engine).ok_or("TASK_ENGINE_UNSUPPORTED")?;
            if !channels.keys().all(|id| id == crate::config::LOCAL_PROVIDER_ID || section.providers.contains_key(id)) {
                return Err("TASK_CHANNEL_UNAVAILABLE".into());
            }
        }
    }
    state::save_access(&state.db, policy)
}

#[tauri::command]
pub(crate) fn local_tasks_mcp_rotate(app: tauri::AppHandle) -> Result<Value, String> {
    #[cfg(windows)]
    {
        let (id, exe) = mcp_endpoint(&app)?;
        let token = state::rotate_access(&app.state::<AppState>().db)?;
        let env: std::collections::BTreeMap<_, _> = stdio_check::environment(&id, &token).into_iter().collect();
        Ok(json!({ "mcpServers": { "ccgui-tasks": { "command": exe, "env": env } } }))
    }
    #[cfg(not(windows))]
    {
        let _ = app;
        Err("TASK_MCP_WINDOWS_ONLY".into())
    }
}

#[tauri::command]
#[cfg(windows)]
pub(crate) async fn local_tasks_mcp_test(app: tauri::AppHandle, token: String) -> Result<(), String> {
    let (id, exe) = mcp_endpoint(&app)?;
    stdio_check::test_connection(&exe, &id, &token).await
}

#[tauri::command]
pub(crate) fn local_tasks_mcp_disable(state: tauri::State<'_, AppState>) -> Result<(), String> {
    if !cfg!(windows) {
        return Err("TASK_MCP_WINDOWS_ONLY".into());
    }
    state::disable_access(&state.db)
}

#[tauri::command]
pub(crate) fn local_task_control(
    app: tauri::AppHandle,
    task_id: String,
    revision: i64,
    take_over: bool,
) -> Result<Task, String> {
    let owner = if take_over {
        Controller::Human
    } else {
        Controller::Bot
    };
    let task = state::control(&app.state::<AppState>().db, &task_id, revision, owner)?;
    notify(&app);
    Ok(task)
}

#[tauri::command]
pub(crate) async fn local_task_stop(
    app: tauri::AppHandle,
    task_id: String,
    revision: i64,
) -> Result<Task, String> {
    let (task, run_id) = state::interrupt(&app.state::<AppState>().db, None, &task_id, revision)?;
    stop(&app, run_id, task).await
}

#[tauri::command]
pub(crate) async fn local_task_stop_pending(
    app: tauri::AppHandle,
    task_id: String,
    run_id: String,
) -> Result<Task, String> {
    #[cfg(windows)]
    if app.try_state::<TaskHost>().is_none() {
        return Err("TASK_MCP_HOST_UNAVAILABLE".into());
    }
    let (task, run_id) = state::interrupt_pending(&app.state::<AppState>().db, &task_id, &run_id)?;
    stop(&app, run_id, task).await
}

#[tauri::command]
pub(crate) async fn local_task_send(
    app: tauri::AppHandle,
    task_id: String,
    revision: i64,
    run_id: String,
    prompt: String,
    options: TurnOptions,
) -> Result<SendResult, String> {
    let permit = state::human_prepare(&app.state::<AppState>().db, &task_id, revision, run_id)?;
    notify(&app);
    launch(&app, permit, prompt, options).await
}

#[cfg(test)]
mod tests;

#[cfg(all(test, windows))]
#[test]
fn local_task_result_can_be_read_in_full_across_utf8_pages() {
    let body = format!(
        "{}🧪{}",
        "x".repeat(RESULT_PAGE_BYTES - 1),
        "汉字".repeat(4_000)
    );
    let task = Task {
        id: "task".into(),
        workspace: "workspace".into(),
        title: "title".into(),
        session_id: Some("session".into()),
        controller: Controller::Bot,
        revision: 1,
        status: "ready".into(),
        run_id: None,
        run_owner: None,
        result: Some(body.clone()),
        updated_at: 0,
        engine: "claude".into(),
        provider_id: "channel".into(),
        model: None,
        reported_model: Some("fixture-model".into()),
        result_run_id: Some("run".into()),
        desktop_permissions: true,
    };
    let mut received = String::new();
    let mut offset = None;
    loop {
        let page = bot_snapshot(task.clone(), offset, offset.map(|_| "run")).unwrap();
        assert_eq!(page["model"], "fixture-model");
        received.push_str(page["result"].as_str().unwrap());
        offset = page["next_result_offset"].as_u64();
        if offset.is_none() {
            break;
        }
    }
    assert_eq!(received, body);
    assert_eq!(
        bot_snapshot(task.clone(), Some(1), Some("earlier")).unwrap_err(),
        "TASK_RESULT_CHANGED"
    );
    assert_eq!(
        bot_snapshot(task, Some(RESULT_PAGE_BYTES as u64), Some("run")).unwrap_err(),
        "INVALID_RESULT_OFFSET"
    );
}
