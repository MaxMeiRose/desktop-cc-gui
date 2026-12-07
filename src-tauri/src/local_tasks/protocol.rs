use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use tokio::io::{AsyncBufRead, AsyncBufReadExt, AsyncReadExt};

pub const FRAME_LIMIT: usize = 512 * 1024;
pub const PIPE_ENV: &str = "CCGUI_TASK_PIPE_ID";
pub const TOKEN_ENV: &str = "CCGUI_TASK_TOKEN";
pub const MCP_VERSIONS: [&str; 4] = ["2025-11-25", "2025-06-18", "2025-03-26", "2024-11-05"];

#[derive(Clone, Copy, Debug, Deserialize, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum Engine {
    Claude,
    Codex,
    Omp,
    Pi,
    Opencode,
}

impl Engine {
    pub const ALL: [Self; 5] = [Self::Claude, Self::Codex, Self::Omp, Self::Pi, Self::Opencode];

    pub fn as_str(self) -> &'static str {
        match self {
            Self::Claude => "claude",
            Self::Codex => "codex",
            Self::Omp => "omp",
            Self::Pi => "pi",
            Self::Opencode => "opencode",
        }
    }
}

#[derive(Debug, Deserialize, Serialize)]
#[serde(tag = "operation", rename_all = "snake_case", deny_unknown_fields)]
pub enum Tool {
    CheckAccess,
    Create {
        engine: Engine,
        request_id: String,
        title: Option<String>,
        prompt: String,
        model: Option<String>,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        workspace: Option<String>,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        channel: Option<String>,
    },
    Get {
        task_id: String,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        result_offset: Option<u64>,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        result_run_id: Option<String>,
    },
    Continue {
        task_id: String,
        revision: i64,
        request_id: String,
        prompt: String,
    },
    Interrupt {
        task_id: String,
        revision: i64,
    },
}

#[derive(Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
pub struct Envelope {
    pub token: String,
    pub tool: Tool,
}

pub type Reply = Result<Value, String>;

pub fn initialize(params: &Value) -> Value {
    let version = params["protocolVersion"].as_str()
        .filter(|version| MCP_VERSIONS.contains(version)).unwrap_or(MCP_VERSIONS[0]);
    json!({"protocolVersion":version,"capabilities":{"tools":{}},"serverInfo":{"name":"ccgui-tasks","version":env!("CARGO_PKG_VERSION")}})
}

pub fn tools() -> Value {
    let task = json!({"type":"string","minLength":1,"maxLength":128});
    let prompt = json!({"type":"string","minLength":1,"maxLength":32768});
    let revision = json!({"type":"integer","minimum":0});
    json!({"tools":[
        {"name":"ccgui_task_create", "description":"Start a task with an engine, workspace, channel and model allowed in CC GUI Settings. Retain task_id and reuse request_id when retrying.",
         "inputSchema":{"type":"object","properties":{"engine":{"type":"string","enum":Engine::ALL.map(Engine::as_str)},"request_id":task,"prompt":prompt,"title":{"type":"string","maxLength":120},"workspace":{"type":"string","description":"Registered workspace ID or exact path; required when several workspaces are allowed."},"channel":{"type":"string","description":"CC GUI channel ID, or native provider ID for OMP, Pi or OpenCode. Omit to use the allowed default."},"model":{"type":"string","minLength":1,"maxLength":256,"description":"Allowed model ID. Use provider/model for a named native provider. Omit to use the allowed default."}}, "required":["engine","request_id","prompt"],"additionalProperties":false}},
        {"name":"ccgui_task_get", "description":"Get task status and the completed turn's output. If next_result_offset is present, read the remaining output using that offset and result_run_id before continuing the task.",
         "annotations":{"readOnlyHint":true}, "inputSchema":{"type":"object","properties":{"task_id":task,"result_offset":{"type":"integer","minimum":0},"result_run_id":task},"required":["task_id"],"additionalProperties":false}},
        {"name":"ccgui_task_continue", "description":"Send another message to the same native session using its engine, channel and model. Requires the current revision and Bot control. Reuse request_id when retrying.",
         "inputSchema":{"type":"object","properties":{"task_id":task,"revision":revision,"request_id":task,"prompt":prompt},"required":["task_id","revision","request_id","prompt"],"additionalProperties":false}},
        {"name":"ccgui_task_interrupt", "description":"Stop the active turn of this task while the Bot controls it, without changing its session or controller.",
         "inputSchema":{"type":"object","properties":{"task_id":task,"revision":revision},"required":["task_id","revision"],"additionalProperties":false}}
    ]})
}

pub fn parse_tool(params: &Value) -> Result<Tool, String> {
    let operation = match params["name"].as_str() {
        Some("ccgui_task_create") => "create",
        Some("ccgui_task_get") => "get",
        Some("ccgui_task_continue") => "continue",
        Some("ccgui_task_interrupt") => "interrupt",
        _ => return Err("UNKNOWN_TASK_TOOL".into()),
    };
    let mut fields = params["arguments"].as_object().cloned().ok_or("INVALID_TASK_REQUEST")?;
    if fields.insert("operation".into(), json!(operation)).is_some() {
        return Err("INVALID_TASK_REQUEST".into());
    }
    serde_json::from_value(Value::Object(fields)).map_err(|_| "INVALID_TASK_REQUEST".into())
}

pub fn tool_result(reply: Reply) -> Value {
    match reply {
        Ok(data) => json!({"content":[{"type":"text","text":data.to_string()}],"structuredContent":data}),
        Err(code) => json!({"content":[{"type":"text","text":code}],"isError":true}),
    }
}

pub fn address(id: &str) -> Result<String, String> {
    if id.len() != 32 || !id.bytes().all(|byte| byte.is_ascii_hexdigit()) {
        return Err("INVALID_TASK_PIPE".into());
    }
    Ok(format!(r"\\.\pipe\ccgui-tasks-{id}"))
}

pub async fn frame(reader: &mut (impl AsyncBufRead + Unpin)) -> Option<Vec<u8>> {
    let mut result = Vec::new();
    reader
        .take(FRAME_LIMIT as u64 + 1)
        .read_until(b'\n', &mut result)
        .await
        .ok()?;
    (result.len() <= FRAME_LIMIT && result.last() == Some(&b'\n')).then_some(result)
}
