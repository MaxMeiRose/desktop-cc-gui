use std::sync::Arc;

use serde::Deserialize;

use crate::engine::{self, PromptContribution, SendResult};
use crate::event_sink::EventSink;
use crate::local_tasks::{
    state::{reject_unscoped, RunPermit, BOT_RUN_PREFIX},
    TurnOptions,
};
use crate::AppState;

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct TurnRequest {
    pub engine: String,
    pub workspace_path: String,
    pub session_id: Option<String>,
    pub prompt: String,
    #[serde(default)]
    pub prompt_contributions: Vec<PromptContribution>,
    pub native_compact: Option<bool>,
    pub image_paths: Option<Vec<String>>,
    pub model: Option<String>,
    pub effort: Option<String>,
    pub permission: Option<String>,
    pub provider_id: Option<String>,
    pub run_id: Option<String>,
    pub computer_use: Option<bool>,
    pub memory_bot: Option<String>,
}

impl TurnRequest {
    fn remote(mut self) -> Self {
        self.computer_use = None;
        self
    }
}

pub(crate) enum Turn {
    Desktop(TurnRequest),
    Remote(TurnRequest),
    Managed {
        prompt: String,
        options: TurnOptions,
        permit: RunPermit,
        sink: Arc<EventSink>,
    },
}

pub(crate) async fn send(state: &AppState, turn: Turn) -> Result<SendResult, String> {
    let observe_remote_input = matches!(&turn, Turn::Remote(_));
    let (request, sink, allowed_tools, permit) = match turn {
        Turn::Desktop(request) => (request, Arc::clone(&state.sink), None, None),
        Turn::Remote(request) => (request.remote(), Arc::clone(&state.sink), None, None),
        Turn::Managed {
            prompt,
            options,
            permit,
            sink,
        } => {
            if !permit.run_id.starts_with(BOT_RUN_PREFIX) {
                return Err("INVALID_TASK_RUN_ID".into());
            }
            let task = &permit.task;
            let allowed_tools = (!task.desktop_permissions && task.engine == "claude").then(|| {
                ["Read", "Glob", "Grep", "AskUserQuestion"]
                    .map(str::to_string)
                    .to_vec()
            });
            let permission = if task.desktop_permissions {
                options.permission
            } else if permit.allow_write && task.engine == "codex" {
                Some("auto".into())
            } else {
                Some("manual".into())
            };
            let request = TurnRequest {
                engine: task.engine.clone(),
                workspace_path: task.workspace.clone(),
                session_id: task.session_id.clone(),
                prompt,
                prompt_contributions: options.prompt_contributions.unwrap_or_default(),
                native_compact: None,
                image_paths: options.image_paths,
                model: task.model.clone().or_else(|| (!task.desktop_permissions).then(|| task.reported_model.clone()).flatten()),
                effort: options.effort,
                permission,
                provider_id: Some(if crate::local_tasks::policy::native_channels(&task.engine) {
                    crate::config::LOCAL_PROVIDER_ID.into()
                } else {
                    task.provider_id.clone()
                }),
                run_id: Some(permit.run_id.clone()),
                computer_use: None,
                memory_bot: None,
            };
            (request, sink, allowed_tools, Some(permit))
        }
    };

    engine::send_message_inner_with_sink(
        state,
        sink,
        request.engine,
        request.workspace_path,
        request.session_id,
        request.prompt,
        request.prompt_contributions,
        request.native_compact,
        request.image_paths,
        request.model,
        request.effort,
        request.permission,
        request.provider_id,
        request.run_id,
        request.computer_use,
        request.memory_bot,
        allowed_tools,
        false,
        permit,
        observe_remote_input,
    )
    .await
}

pub(crate) enum Interrupt {
    Interactive(String),
    ManagedRun(String),
}

pub(crate) async fn interrupt(state: &AppState, target: Interrupt) -> Result<bool, String> {
    let (key, managed) = match target {
        Interrupt::Interactive(key) => {
            reject_unscoped(&state.db, None, &key)?;
            (key, false)
        }
        Interrupt::ManagedRun(run_id) => (run_id, true),
    };
    let registry = Arc::clone(&state.processes);
    tauri::async_runtime::spawn_blocking(move || registry.kill(&key))
        .await
        .map_err(|error| {
            if managed {
                "TASK_INTERRUPT_FAILED".into()
            } else {
                error.to_string()
            }
        })
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn remote_turn_accepts_minimal_client_request_without_desktop_capabilities() {
        let request: TurnRequest = serde_json::from_value(json!({
            "engine": "codex",
            "workspacePath": "workspace",
            "sessionId": "session",
            "prompt": "继续",
            "computerUse": true,
        }))
        .unwrap();
        let request = request.remote();
        assert_eq!(request.engine, "codex");
        assert_eq!(request.session_id.as_deref(), Some("session"));
        assert_eq!(request.prompt, "继续");
        assert!(request.prompt_contributions.is_empty());
        assert!(request.model.is_none());
        assert!(request.computer_use.is_none());
    }
}
