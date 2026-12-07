use parking_lot::MutexGuard;
use std::path::Path;

use rusqlite::{params, Connection, OptionalExtension, Row};
use serde::Serialize;
use sha2::{Digest, Sha256};
use uuid::Uuid;

use crate::db::Db;
use super::http_access;
use super::policy::{self, Policy, StoredPolicy, ENGINES};

pub(crate) const BOT_RUN_PREFIX: &str = "local-task-";

pub fn migrate(conn: &Connection) -> rusqlite::Result<()> {
    policy::migrate(conn)?;
    http_access::migrate(conn)?;
    conn.execute_batch(
        "CREATE TABLE IF NOT EXISTS local_task_bridge (
            singleton INTEGER PRIMARY KEY CHECK (singleton = 1),
            pipe_id TEXT NOT NULL
        );
        CREATE TABLE IF NOT EXISTS local_task_grants (
            workspace TEXT PRIMARY KEY,
            workspace_id TEXT,
            canonical_workspace TEXT NOT NULL,
            token_hash TEXT UNIQUE,
            allow_write INTEGER NOT NULL CHECK (allow_write IN (0, 1))
        );",
    )?;
    let has_column = |table: &str, column: &str| {
        conn.query_row(
            "SELECT EXISTS(SELECT 1 FROM pragma_table_info(?1) WHERE name=?2)",
            params![table, column],
            |row| row.get::<_, bool>(0),
        )
    };
    if !has_column("local_task_grants", "workspace_id")? {
        conn.execute_batch(
            "ALTER TABLE local_task_grants ADD COLUMN workspace_id TEXT;
             UPDATE local_task_grants SET token_hash=NULL;",
        )?;
    }
    if has_column("local_tasks", "id")? && !has_column("local_tasks", "desktop_permissions")? {
        let has_engine = has_column("local_tasks", "engine")?;
        let tx = conn.unchecked_transaction()?;
        let has_requests = tx.query_row(
            "SELECT EXISTS(SELECT 1 FROM sqlite_schema WHERE type='table' AND name='local_task_requests')",
            [],
            |row| row.get::<_, bool>(0),
        )?;
        if has_requests {
            tx.execute_batch(
                "ALTER TABLE local_task_requests RENAME TO local_task_requests_previous;",
            )?;
        }
        tx.execute_batch("ALTER TABLE local_tasks RENAME TO local_tasks_previous;")?;
        create_task_tables(&tx)?;
        if has_engine {
            tx.execute_batch(
                "INSERT INTO local_tasks(id,workspace,title,session_id,controller,revision,status,run_id,run_owner,result,
                    updated_at,engine,provider_id,model,reported_model,result_run_id)
                 SELECT id,workspace,title,session_id,controller,revision,status,run_id,run_owner,result,
                    updated_at,engine,provider_id,model,reported_model,result_run_id FROM local_tasks_previous;",
            )?;
        } else {
            tx.execute(
            "INSERT INTO local_tasks(id,workspace,title,session_id,controller,revision,status,run_id,run_owner,result,updated_at,engine,provider_id)
             SELECT id,workspace,title,session_id,controller,revision,status,run_id,run_owner,result,updated_at,'codex',?1
             FROM local_tasks_previous;",
            [crate::config::LOCAL_PROVIDER_ID],
            )?;
        }
        if has_requests {
            tx.execute_batch(
                "INSERT INTO local_task_requests SELECT workspace,request_id,fingerprint,task_id FROM local_task_requests_previous;
                 DROP TABLE local_task_requests_previous;",
            )?;
        }
        tx.execute_batch("DROP TABLE local_tasks_previous;")?;
        tx.commit()?;
    }
    create_task_tables(conn)?;
    conn.execute_batch(
        "CREATE INDEX IF NOT EXISTS idx_local_tasks_workspace ON local_tasks(workspace, updated_at);
         CREATE INDEX IF NOT EXISTS idx_local_task_legacy_request_id ON local_task_requests(request_id);
         CREATE TABLE IF NOT EXISTS local_task_client_requests (
             client_id TEXT NOT NULL,
             request_id TEXT NOT NULL,
             fingerprint TEXT NOT NULL,
             task_id TEXT NOT NULL REFERENCES local_tasks(id),
             PRIMARY KEY (client_id, request_id)
         );",
    )
}

fn create_task_tables(conn: &Connection) -> rusqlite::Result<()> {
    conn.execute_batch(
        "CREATE TABLE IF NOT EXISTS local_tasks (
            id TEXT PRIMARY KEY,
            workspace TEXT NOT NULL,
            title TEXT NOT NULL,
            engine TEXT NOT NULL CHECK (engine IN ('claude','codex','omp','pi','opencode')),
            desktop_permissions INTEGER NOT NULL DEFAULT 0 CHECK (desktop_permissions IN (0, 1)),
            provider_id TEXT NOT NULL,
            model TEXT,
            reported_model TEXT,
            session_id TEXT,
            controller TEXT NOT NULL CHECK (controller IN ('bot', 'human')),
            revision INTEGER NOT NULL DEFAULT 0,
            status TEXT NOT NULL CHECK (status IN
                ('starting', 'running', 'waiting', 'stopping', 'ready', 'interrupted', 'failed')),
            run_id TEXT UNIQUE,
            run_owner TEXT CHECK (run_owner IN ('bot', 'human')),
            result TEXT,
            result_run_id TEXT,
            updated_at INTEGER NOT NULL DEFAULT (unixepoch()),
            UNIQUE (engine, session_id),
            CHECK ((run_id IS NULL) = (run_owner IS NULL)),
            FOREIGN KEY (workspace) REFERENCES local_task_grants(workspace)
        );
        CREATE TABLE IF NOT EXISTS local_task_requests (
            workspace TEXT NOT NULL,
            request_id TEXT NOT NULL,
            fingerprint TEXT NOT NULL,
            task_id TEXT NOT NULL,
            PRIMARY KEY (workspace, request_id),
            FOREIGN KEY (task_id) REFERENCES local_tasks(id)
        );",
    )
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize)]
#[serde(rename_all = "lowercase")]
pub(crate) enum Controller {
    Bot,
    Human,
}

impl Controller {
    fn read(value: String) -> Self {
        if value == "human" {
            Self::Human
        } else {
            Self::Bot
        }
    }

    fn as_str(self) -> &'static str {
        if self == Self::Human {
            "human"
        } else {
            "bot"
        }
    }
}

#[derive(Clone, Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct Task {
    pub id: String,
    pub workspace: String,
    pub title: String,
    pub session_id: Option<String>,
    pub controller: Controller,
    pub revision: i64,
    pub status: String,
    pub run_id: Option<String>,
    pub run_owner: Option<Controller>,
    #[serde(skip_serializing)]
    pub result: Option<String>,
    pub updated_at: i64,
    pub engine: String,
    pub provider_id: String,
    pub model: Option<String>,
    pub reported_model: Option<String>,
    #[serde(skip_serializing)]
    pub result_run_id: Option<String>,
    #[serde(skip_serializing)]
    pub desktop_permissions: bool,
}

const TASK_COLUMNS: &str =
    "id,workspace,title,session_id,controller,revision,status,run_id,run_owner,{result},updated_at,engine,provider_id,model,reported_model,result_run_id,desktop_permissions";

fn read_task(row: &Row<'_>) -> rusqlite::Result<Task> {
    Ok(Task {
        id: row.get(0)?,
        workspace: row.get(1)?,
        title: row.get(2)?,
        session_id: row.get(3)?,
        controller: Controller::read(row.get(4)?),
        revision: row.get(5)?,
        status: row.get(6)?,
        run_id: row.get(7)?,
        run_owner: row.get::<_, Option<String>>(8)?.map(Controller::read),
        result: row.get(9)?,
        updated_at: row.get(10)?,
        engine: row.get(11)?,
        provider_id: row.get(12)?,
        model: row.get(13)?,
        reported_model: row.get(14)?,
        result_run_id: row.get(15)?,
        desktop_permissions: row.get(16)?,
    })
}

pub(super) fn storage_error(_: rusqlite::Error) -> String {
    "TASK_STORAGE_ERROR".into()
}

pub(super) fn connection(db: &Db) -> Result<MutexGuard<'_, Connection>, String> {
    Ok(db.0.lock())
}

fn read(conn: &Connection, id: &str) -> Result<Task, String> {
    let columns = TASK_COLUMNS.replace("{result}", "result");
    conn.query_row(
        &format!("SELECT {columns} FROM local_tasks WHERE id=?1"),
        [id],
        read_task,
    )
    .optional()
    .map_err(storage_error)?
    .ok_or_else(|| "TASK_NOT_FOUND".into())
}

pub(super) fn get(db: &Db, id: &str) -> Result<Task, String> {
    let conn = connection(db)?;
    read(&conn, id)
}

pub(super) fn list(db: &Db) -> Result<Vec<Task>, String> {
    let conn = connection(db)?;
    let columns = TASK_COLUMNS.replace("{result}", "NULL");
    let mut stmt = conn
        .prepare(&format!(
            "SELECT {columns} FROM local_tasks ORDER BY updated_at DESC,rowid DESC"
        ))
        .map_err(storage_error)?;
    let rows = stmt.query_map([], read_task).map_err(storage_error)?;
    rows.collect::<Result<_, _>>().map_err(storage_error)
}

pub(super) fn bridge_id(db: &Db) -> Result<String, String> {
    let conn = connection(db)?;
    conn.execute(
        "INSERT OR IGNORE INTO local_task_bridge(singleton,pipe_id) VALUES(1,?1)",
        [uuid()],
    )
    .map_err(storage_error)?;
    conn.query_row(
        "SELECT pipe_id FROM local_task_bridge WHERE singleton=1",
        [],
        |row| row.get(0),
    )
    .map_err(storage_error)
}

pub(super) fn recover(db: &Db) -> Result<(), String> {
    connection(db)?.execute(
        "UPDATE local_tasks SET status='interrupted',run_id=NULL,run_owner=NULL,updated_at=unixepoch()
         WHERE run_id IS NOT NULL", [],
    ).map_err(storage_error)?;
    Ok(())
}

pub(super) fn uuid() -> String {
    Uuid::new_v4().simple().to_string()
}

pub(super) fn digest(text: &str) -> String {
    format!("{:x}", Sha256::digest(text.as_bytes()))
}

pub(super) fn check_workspace(conn: &Connection, workspace: &str) -> Result<(String, String), String> {
    let (workspace_id, meta): (String, Option<String>) = conn
        .query_row(
            "SELECT id,meta FROM workspaces WHERE path=?1",
            [workspace],
            |row| Ok((row.get(0)?, row.get(1)?)),
        )
        .optional()
        .map_err(storage_error)?
        .ok_or_else(|| "WORKSPACE_NOT_REGISTERED".to_string())?;
    if crate::engine::wsl_transport::transport_from_meta_json(meta.as_deref()).is_some() {
        return Err("TASK_LOCAL_WORKSPACE_REQUIRED".into());
    }
    let canonical = std::fs::canonicalize(Path::new(workspace))
        .map_err(|_| "WORKSPACE_NOT_AVAILABLE".to_string())?;
    if !canonical.is_dir() {
        return Err("WORKSPACE_NOT_AVAILABLE".into());
    }
    canonical
        .into_os_string()
        .into_string()
        .map(|path| (workspace_id, path))
        .map_err(|_| "WORKSPACE_NOT_AVAILABLE".into())
}

pub(super) fn local_workspace_candidates(conn: &Connection) -> Result<Vec<(String, String)>, String> {
    let mut statement = conn.prepare("SELECT id,path,meta FROM workspaces").map_err(storage_error)?;
    let rows = statement.query_map([], |row| {
        Ok((row.get::<_, String>(0)?, row.get::<_, String>(1)?, row.get::<_, Option<String>>(2)?))
    }).map_err(storage_error)?;
    let mut workspaces = Vec::new();
    for row in rows {
        let (id, path, meta) = row.map_err(storage_error)?;
        if Path::new(&path).is_absolute() && crate::engine::wsl_transport::transport_from_meta_json(meta.as_deref()).is_none() {
            workspaces.push((id, path));
        }
    }
    Ok(workspaces)
}

pub(super) fn access_settings(db: &Db) -> Result<Option<(Policy, Option<String>)>, String> {
    let conn = connection(db)?;
    Ok(policy::read(&conn)?.map(|(access, hash)| {
        (access.scope, hash.and_then(|value| value.get(..12).map(str::to_string)))
    }))
}

#[cfg(windows)]
pub(super) fn workspace_ids(db: &Db) -> Result<Vec<String>, String> {
    let conn = connection(db)?;
    Ok(local_workspace_candidates(&conn)?.into_iter().map(|(id, _)| id).collect())
}

#[cfg(windows)]
pub(super) fn legacy_enabled(db: &Db) -> Result<bool, String> {
    connection(db)?.query_row(
        "SELECT EXISTS(SELECT 1 FROM local_task_grants WHERE token_hash IS NOT NULL)",
        [], |row| row.get(0),
    ).map_err(storage_error)
}

pub(super) fn save_access(db: &Db, scope: Policy) -> Result<(), String> {
    let conn = connection(db)?;
    policy::save(&conn, scope)
}

pub(super) fn rotate_access(db: &Db) -> Result<String, String> {
    let token = format!("{}{}", uuid(), uuid());
    let mut conn = connection(db)?;
    let tx = conn.transaction().map_err(storage_error)?;
    policy::set_key(&tx, Some(&digest(&token)))?;
    tx.commit().map_err(storage_error)?;
    Ok(token)
}

pub(super) fn disable_access(db: &Db) -> Result<(), String> {
    let mut conn = connection(db)?;
    let tx = conn.transaction().map_err(storage_error)?;
    policy::set_key(&tx, None)?;
    tx.commit().map_err(storage_error)
}

#[cfg(test)]
pub(super) fn grant(db: &Db, workspace: &str, allow_write: bool) -> Result<String, String> {
    let conn = connection(db)?;
    let (workspace_id, canonical) = check_workspace(&conn, workspace)?;
    let token = format!("{}{}", uuid(), uuid());
    conn.execute(
        "INSERT INTO local_task_grants(workspace,workspace_id,canonical_workspace,token_hash,allow_write)
         VALUES(?1,?2,?3,?4,?5) ON CONFLICT(workspace) DO UPDATE SET workspace_id=excluded.workspace_id,
         canonical_workspace=excluded.canonical_workspace,token_hash=excluded.token_hash,allow_write=excluded.allow_write",
        params![workspace, workspace_id, canonical, digest(&token), allow_write],
    ).map_err(storage_error)?;
    Ok(token)
}

#[cfg(test)]
pub(super) fn revoke(db: &Db, workspace: &str) -> Result<(), String> {
    let mut conn = connection(db)?;
    let tx = conn.transaction().map_err(storage_error)?;
    revoke_in(&tx, workspace).map_err(storage_error)?;
    tx.commit().map_err(storage_error)
}

pub(crate) fn revoke_in(conn: &Connection, workspace: &str) -> rusqlite::Result<()> {
    conn.execute(
        "UPDATE local_task_grants SET token_hash=NULL WHERE workspace=?1",
        [workspace],
    )?;
    conn.execute(
        "UPDATE local_tasks SET status='interrupted',run_id=NULL,run_owner=NULL,updated_at=unixepoch()
         WHERE workspace=?1 AND run_owner='bot' AND status='starting'", [workspace],
    )?;
    Ok(())
}

#[cfg(test)]
pub(super) fn is_granted(db: &Db, workspace: &str) -> Result<bool, String> {
    connection(db)?.query_row(
        "SELECT EXISTS(SELECT 1 FROM local_task_grants g JOIN workspaces w ON g.workspace_id=w.id
         WHERE g.workspace=?1 AND w.path=g.workspace AND g.token_hash IS NOT NULL)",
        [workspace], |row| row.get(0),
    ).map_err(storage_error)
}

enum Access {
    Legacy { workspace: String, workspace_id: String, allow_write: bool },
    Desktop { policy: StoredPolicy, client_id: String },
}

impl Access {
    fn authorize(&self, conn: &Connection, task: &Task) -> Result<(), String> {
        match self {
            Self::Legacy { workspace, .. } if task.workspace == *workspace && !task.desktop_permissions => Ok(()),
            Self::Legacy { .. } => Err("TASK_NOT_FOUND".into()),
            Self::Desktop { policy, .. } => policy.authorize(conn, task),
        }
    }

    fn request_client_id(&self) -> String {
        match self {
            Self::Desktop { client_id, .. } => client_id.clone(),
            Self::Legacy { workspace_id, .. } => format!("legacy:{workspace_id}"),
        }
    }
}

fn token_hash(token: &str) -> Result<String, String> {
    let secret = token.strip_prefix(http_access::TOKEN_PREFIX).unwrap_or(token);
    if secret.len() != 64 || !secret.bytes().all(|byte| byte.is_ascii_hexdigit()) {
        return Err("TASK_UNAUTHORIZED".into());
    }
    let hash = digest(token);
    Ok(if token.starts_with(http_access::TOKEN_PREFIX) {
        format!("{}{hash}", http_access::HASH_PREFIX)
    } else {
        hash
    })
}

fn authenticate(conn: &Connection, token: &str) -> Result<Access, String> {
    authenticate_hash(conn, &token_hash(token)?)
}

#[cfg(windows)]
pub(super) fn authenticate_stdio(db: &Db, token: &str) -> Result<(), String> {
    if token.len() != 64 {
        return Err("TASK_UNAUTHORIZED".into());
    }
    let conn = connection(db)?;
    authenticate(&conn, token).map(|_| ())
}

#[cfg(windows)]
pub(super) fn authenticate_http(db: &Db, token: &str) -> Result<(), String> {
    if !token.starts_with(http_access::TOKEN_PREFIX) {
        return Err("TASK_UNAUTHORIZED".into());
    }
    let conn = connection(db)?;
    authenticate(&conn, token).map(|_| ())
}

fn authenticate_hash(conn: &Connection, hash: &str) -> Result<Access, String> {
    if let Some(hash) = hash.strip_prefix(http_access::HASH_PREFIX) {
        let id = http_access::client_id(conn, hash)?.ok_or("TASK_UNAUTHORIZED")?;
        return policy::read(conn)?.map(|(policy, _)| Access::Desktop {
            policy,
            client_id: format!("http:{id}"),
        })
            .ok_or_else(|| "TASK_UNAUTHORIZED".into());
    }
    if let Some((policy, Some(stored_hash))) = policy::read(conn)? {
        return if stored_hash == hash {
            Ok(Access::Desktop { policy, client_id: "stdio".into() })
        } else {
            Err("TASK_UNAUTHORIZED".into())
        };
    }
    let (workspace, bound, canonical, allow_write): (String, String, String, bool) = conn
        .query_row(
            "SELECT workspace,workspace_id,canonical_workspace,allow_write FROM local_task_grants
         WHERE token_hash=?1 AND workspace_id IS NOT NULL",
            [hash],
            |row| Ok((row.get(0)?, row.get(1)?, row.get(2)?, row.get(3)?)),
        )
        .optional()
        .map_err(storage_error)?
        .ok_or_else(|| "TASK_UNAUTHORIZED".to_string())?;
    let (current_id, current_path) = check_workspace(conn, &workspace).map_err(|_| "TASK_UNAUTHORIZED")?;
    if bound != current_id || canonical != current_path {
        return Err("TASK_UNAUTHORIZED".into());
    }
    Ok(Access::Legacy { workspace, workspace_id: bound, allow_write })
}

pub(super) fn bot_get(db: &Db, token: &str, id: &str) -> Result<Task, String> {
    let conn = connection(db)?;
    let access = authenticate(&conn, token)?;
    let task = read(&conn, id)?;
    access.authorize(&conn, &task)?;
    Ok(task)
}

#[derive(Clone)]
pub(crate) struct RunPermit {
    pub(crate) task: Task,
    pub(crate) run_id: String,
    pub(super) controller: Controller,
    pub(crate) allow_write: bool,
    token_hash: Option<String>,
}

fn require_control(task: &Task, controller: Controller, revision: i64) -> Result<(), String> {
    if task.controller != controller {
        return Err(if task.controller == Controller::Human {
            "HUMAN_IN_CONTROL"
        } else {
            "BOT_IN_CONTROL"
        }
        .into());
    }
    if task.revision != revision {
        return Err("STALE_CONTROL".into());
    }
    Ok(())
}

fn reserve(conn: &Connection, task: &Task, owner: Controller, run_id: &str) -> Result<(), String> {
    if task.run_id.is_some() {
        return Err("TURN_IN_PROGRESS".into());
    }
    if owner == Controller::Bot {
        let busy: bool = conn
            .query_row(
                "SELECT EXISTS (SELECT 1 FROM local_tasks WHERE run_owner='bot')",
                [],
                |row| row.get(0),
            )
            .map_err(storage_error)?;
        if busy {
            return Err("BOT_CAPACITY_REACHED".into());
        }
    }
    conn.execute(
        "UPDATE local_tasks SET run_id=?2,run_owner=?3,status='starting',result=NULL,result_run_id=NULL,updated_at=unixepoch() WHERE id=?1",
        params![task.id, run_id, owner.as_str()],
    ).map_err(storage_error)?;
    Ok(())
}

#[derive(Serialize)]
pub(super) enum Target<'a> {
    Create {
        engine: &'a str,
        model: Option<&'a str>,
        #[serde(skip_serializing_if = "Option::is_none")]
        workspace: Option<&'a str>,
        #[serde(skip_serializing_if = "Option::is_none")]
        channel: Option<&'a str>,
    },
    Continue {
        task_id: &'a str,
        revision: i64,
    },
}

pub(super) struct Selection {
    pub provider_id: String,
    pub model: Option<String>,
}

fn replay_request(
    conn: &Connection,
    access: &Access,
    client_id: &str,
    request_id: &str,
    fingerprint: &str,
) -> Result<Option<Task>, String> {
    let read_request = |row: &Row<'_>| Ok((row.get::<_, String>(0)?, row.get::<_, String>(1)?));
    let owned = conn.query_row(
        "SELECT fingerprint,task_id FROM local_task_client_requests WHERE client_id=?1 AND request_id=?2",
        params![client_id, request_id],
        read_request,
    ).optional().map_err(storage_error)?;
    let prior = if owned.is_some() {
        owned
    } else {
        let legacy_workspace = match access {
            Access::Legacy { workspace, .. } => Some(workspace.as_str()),
            Access::Desktop { .. } => None,
        };
        let mut statement = conn.prepare(
            "SELECT fingerprint,task_id FROM local_task_requests
             WHERE request_id=?1 AND (?2 IS NULL OR workspace=?2)
             ORDER BY (fingerprint=?3) DESC LIMIT 2",
        ).map_err(storage_error)?;
        let mut rows = statement.query_map(params![request_id, legacy_workspace, fingerprint], read_request)
            .map_err(storage_error)?;
        let first = rows.next().transpose().map_err(storage_error)?;
        if rows.next().transpose().map_err(storage_error)?.is_some_and(|(saved, _)| saved == fingerprint) {
            return Err("TASK_REQUEST_ID_REUSED".into());
        }
        first
    };
    let Some((saved, id)) = prior else { return Ok(None) };
    if saved != fingerprint {
        return Err("TASK_REQUEST_ID_REUSED".into());
    }
    let task = read(conn, &id)?;
    access.authorize(conn, &task)?;
    Ok(Some(task))
}

pub(super) fn bot_prepare(
    db: &Db,
    token: &str,
    target: Target<'_>,
    request_id: &str,
    title: &str,
    prompt: &str,
    select: impl FnOnce(&str, Option<&str>) -> Result<Selection, String>,
) -> Result<(Task, Option<RunPermit>), String> {
    if request_id.is_empty()
        || request_id.len() > 128
        || !request_id
            .bytes()
            .all(|byte| byte.is_ascii_alphanumeric() || matches!(byte, b'_' | b'-'))
        || prompt.trim().is_empty()
        || prompt.chars().count() > 32_768
        || title.chars().count() > 120
    {
        return Err("INVALID_TASK_REQUEST".into());
    }
    if let Target::Create { engine, model, channel, .. } = &target {
        if !ENGINES.contains(engine)
            || model.is_some_and(|value| !policy::valid_model(value.trim()) || value.chars().any(char::is_control))
            || channel.is_some_and(|value| !policy::valid_model(value))
        {
            return Err("INVALID_TASK_REQUEST".into());
        }
    }
    let fingerprint = digest(&serde_json::json!([&target, title, prompt]).to_string());
    let mut conn = connection(db)?;
    let tx = conn.transaction().map_err(storage_error)?;
    let token_hash = token_hash(token)?;
    let access = authenticate_hash(&tx, &token_hash)?;
    let client_id = access.request_client_id();
    if let Some(task) = replay_request(&tx, &access, &client_id, request_id, &fingerprint)? {
        return Ok((task, None));
    }
    let (workspace, desktop_permissions, allow_write) = match &target {
        Target::Create { engine, workspace, channel, .. } => match &access {
            Access::Legacy { workspace: bound, allow_write, .. } => {
                if !matches!(*engine, "claude" | "codex") || channel.is_some()
                    || workspace.is_some_and(|requested| requested != bound)
                {
                    return Err("TASK_UNAUTHORIZED".into());
                }
                (bound.clone(), false, *allow_write)
            }
            Access::Desktop { policy, .. } => (policy.workspace(&tx, *workspace)?, true, false),
        },
        Target::Continue { task_id, .. } => {
            let task = read(&tx, task_id)?;
            access.authorize(&tx, &task)?;
            match &access {
                Access::Legacy { allow_write, .. } => (task.workspace, false, *allow_write),
                Access::Desktop { .. } => (task.workspace, true, false),
            }
        }
    };
    let task = match target {
        Target::Continue { task_id, revision } => {
            let task = read(&tx, task_id)?;
            require_control(&task, Controller::Bot, revision)?;
            if desktop_permissions && !task.desktop_permissions {
                tx.execute("UPDATE local_tasks SET desktop_permissions=1 WHERE id=?1", [task_id]).map_err(storage_error)?;
            }
            task
        }
        Target::Create { engine, model, channel, .. } => {
            let model = model.map(str::trim);
            let selection = match &access {
                Access::Legacy { .. } => select(engine, model)?,
                Access::Desktop { policy, .. } => {
                    if !policy.scope.engines.contains_key(engine) {
                        return Err("TASK_ENGINE_NOT_ALLOWED".into());
                    }
                    let defaults = select(engine, None)?;
                    let selection = policy.select(engine, channel, model, defaults)?;
                    let (id, canonical) = check_workspace(&tx, &workspace)?;
                    tx.execute(
                        "INSERT INTO local_task_grants(workspace,workspace_id,canonical_workspace,allow_write)
                         VALUES(?1,?2,?3,0) ON CONFLICT(workspace) DO NOTHING",
                        params![workspace, id, canonical],
                    ).map_err(storage_error)?;
                    selection
                }
            };
            let id = uuid();
            let title = if title.trim().is_empty() {
                prompt.trim()
            } else {
                title.trim()
            };
            let title: String = title
                .lines()
                .next()
                .unwrap_or_default()
                .chars()
                .take(100)
                .collect();
            tx.execute(
            "INSERT INTO local_tasks(id,workspace,title,engine,provider_id,model,controller,status,desktop_permissions)
             VALUES(?1,?2,?3,?4,?5,?6,'bot','ready',?7)",
            params![id, workspace, title, engine, selection.provider_id, selection.model, desktop_permissions],
        ).map_err(storage_error)?;
            read(&tx, &id)?
        }
    };
    let run_id = format!("{BOT_RUN_PREFIX}{}", uuid());
    reserve(&tx, &task, Controller::Bot, &run_id)?;
    tx.execute(
        "INSERT INTO local_task_client_requests(client_id,request_id,fingerprint,task_id) VALUES(?1,?2,?3,?4)",
        params![client_id, request_id, fingerprint, task.id],
    ).map_err(storage_error)?;
    let task = read(&tx, &task.id)?;
    tx.commit().map_err(storage_error)?;
    Ok((
        task.clone(),
        Some(RunPermit {
            task,
            run_id,
            controller: Controller::Bot,
            allow_write,
            token_hash: Some(token_hash),
        }),
    ))
}

pub(super) fn human_prepare(
    db: &Db,
    id: &str,
    revision: i64,
    run_id: String,
) -> Result<RunPermit, String> {
    let mut conn = connection(db)?;
    let tx = conn.transaction().map_err(storage_error)?;
    let task = read(&tx, id)?;
    require_control(&task, Controller::Human, revision)?;
    if task.session_id.is_none() {
        return Err("TASK_SESSION_NOT_READY".into());
    }
    check_workspace(&tx, &task.workspace)?;
    let allow_write = !task.desktop_permissions && workspace_write(&tx, &task.workspace)?;
    reserve(&tx, &task, Controller::Human, &run_id)?;
    let task = read(&tx, id)?;
    tx.commit().map_err(storage_error)?;
    Ok(RunPermit {
        task,
        run_id,
        controller: Controller::Human,
        allow_write,
        token_hash: None,
    })
}

fn workspace_write(conn: &Connection, workspace: &str) -> Result<bool, String> {
    conn.query_row(
        "SELECT allow_write FROM local_task_grants WHERE workspace=?1",
        [workspace],
        |row| row.get(0),
    )
    .map_err(storage_error)
}

pub(crate) fn claim(
    db: &Db,
    permit: &RunPermit,
    session_id: Option<&str>,
    run_id: &str,
) -> Result<(), String> {
    let mut conn = connection(db)?;
    let tx = conn.transaction().map_err(storage_error)?;
    let task = read(&tx, &permit.task.id)?;
    require_control(&task, permit.controller, permit.task.revision)?;
    if task.session_id.as_deref() != session_id
        || task.run_id.as_deref() != Some(run_id)
        || task.status != "starting"
        || permit.run_id != run_id
    {
        return Err("STALE_TASK_RUN".into());
    }
    if let Some(hash) = &permit.token_hash {
        let access = authenticate_hash(&tx, hash).map_err(|_| "TASK_AUTHORIZATION_CHANGED")?;
        access.authorize(&tx, &task).map_err(|_| "TASK_AUTHORIZATION_CHANGED")?;
        if matches!(access, Access::Legacy { allow_write, .. } if allow_write != permit.allow_write) {
            return Err("TASK_AUTHORIZATION_CHANGED".into());
        }
    } else {
        let (workspace_id, canonical) = check_workspace(&tx, &task.workspace)?;
        if !task.desktop_permissions {
            let (bound, previous, allow_write): (Option<String>, String, bool) = tx.query_row(
                "SELECT workspace_id,canonical_workspace,allow_write FROM local_task_grants WHERE workspace=?1",
                [&task.workspace], |row| Ok((row.get(0)?, row.get(1)?, row.get(2)?)),
            ).map_err(storage_error)?;
            if bound.as_deref() != Some(workspace_id.as_str()) || previous != canonical || allow_write != permit.allow_write {
                return Err("TASK_AUTHORIZATION_CHANGED".into());
            }
        }
    }
    tx.execute(
        "UPDATE local_tasks SET status='running',updated_at=unixepoch() WHERE id=?1",
        [&task.id],
    )
    .map_err(storage_error)?;
    tx.commit().map_err(storage_error)
}

pub(crate) fn reject_unscoped(db: &Db, engine: Option<&str>, key: &str) -> Result<(), String> {
    let found: bool = connection(db)?
        .query_row(
            "SELECT EXISTS (SELECT 1 FROM local_tasks WHERE run_id=?1 OR (session_id=?1 AND (?2 IS NULL OR engine=?2)))",
            params![key, engine],
            |row| row.get(0),
        )
        .map_err(storage_error)?;
    if found {
        Err("MANAGED_TASK_CONTROL_REQUIRED".into())
    } else {
        Ok(())
    }
}

pub(crate) fn allow_human_question(db: &Db, key: &str) -> Result<(), String> {
    let owner: Option<String> = connection(db)?
        .query_row(
            "SELECT controller FROM local_tasks WHERE run_id=?1 OR (session_id=?1 AND run_id IS NOT NULL)
             ORDER BY (run_id=?1) DESC LIMIT 1",
            [key],
            |row| row.get(0),
        )
        .optional()
        .map_err(storage_error)?;
    if owner.as_deref() == Some("bot") {
        Err("BOT_IN_CONTROL".into())
    } else {
        Ok(())
    }
}

pub(super) fn control(db: &Db, id: &str, revision: i64, owner: Controller) -> Result<Task, String> {
    let mut conn = connection(db)?;
    let tx = conn.transaction().map_err(storage_error)?;
    let task = read(&tx, id)?;
    if task.revision != revision {
        return Err("STALE_CONTROL".into());
    }
    if task.controller == owner {
        return Ok(task);
    }
    if task.session_id.is_none() {
        return Err("TASK_SESSION_NOT_READY".into());
    }
    if owner == Controller::Bot
        && (task.run_owner == Some(Controller::Human) || task.status == "waiting")
    {
        return Err("TURN_IN_PROGRESS".into());
    }
    if owner == Controller::Bot {
        let desktop = policy::read(&tx)?;
        let mut desktop_authorized = false;
        if let Some((policy, key)) = desktop {
            if key.is_some() {
                policy.authorize(&tx, &task)?;
                desktop_authorized = true;
            } else if http_access::has_clients(&tx)? {
                match policy.authorize(&tx, &task) {
                    Ok(()) => desktop_authorized = true,
                    Err(error) if task.desktop_permissions => return Err(error),
                    Err(_) => {}
                }
            }
        }
        if !desktop_authorized && (task.desktop_permissions || !tx
            .query_row(
                "SELECT EXISTS(SELECT 1 FROM local_task_grants g JOIN workspaces w ON g.workspace_id=w.id
                 WHERE g.workspace=?1 AND w.path=g.workspace AND g.token_hash IS NOT NULL)",
                [&task.workspace],
                |row| row.get::<_, bool>(0),
            )
            .map_err(storage_error)?)
        {
            return Err("TASK_UNAUTHORIZED".into());
        }
    }
    if owner == Controller::Human && task.status == "starting" {
        tx.execute(
            "UPDATE local_tasks SET status='interrupted',run_id=NULL,run_owner=NULL WHERE id=?1",
            [id],
        )
        .map_err(storage_error)?;
    }
    tx.execute(
        "UPDATE local_tasks SET controller=?2,revision=revision+1,updated_at=unixepoch() WHERE id=?1",
        params![id, owner.as_str()],
    ).map_err(storage_error)?;
    let changed = read(&tx, id)?;
    tx.commit().map_err(storage_error)?;
    Ok(changed)
}

pub(super) fn interrupt(
    db: &Db,
    token: Option<&str>,
    id: &str,
    revision: i64,
) -> Result<(Task, Option<String>), String> {
    let mut conn = connection(db)?;
    let tx = conn.transaction().map_err(storage_error)?;
    let (task, controller) = if let Some(token) = token {
        let access = authenticate(&tx, token)?;
        let task = read(&tx, id)?;
        access.authorize(&tx, &task)?;
        (task, Controller::Bot)
    } else {
        (read(&tx, id)?, Controller::Human)
    };
    require_control(&task, controller, revision)?;
    let run_id = interrupt_task(&tx, task)?;
    let updated = read(&tx, id)?;
    tx.commit().map_err(storage_error)?;
    Ok((updated, run_id))
}

pub(super) fn interrupt_pending(
    db: &Db,
    id: &str,
    expected_run: &str,
) -> Result<(Task, Option<String>), String> {
    let mut conn = connection(db)?;
    let tx = conn.transaction().map_err(storage_error)?;
    let task = read(&tx, id)?;
    if task.run_owner != Some(Controller::Bot) || task.run_id.as_deref() != Some(expected_run) {
        return Err("STALE_TASK_RUN".into());
    }
    let run_id = interrupt_task(&tx, task)?;
    let updated = read(&tx, id)?;
    tx.commit().map_err(storage_error)?;
    Ok((updated, run_id))
}

fn interrupt_task(conn: &Connection, task: Task) -> Result<Option<String>, String> {
    let run_id = match (task.run_id, task.status.as_str()) {
        (Some(_), "starting") => {
            conn.execute(
                "UPDATE local_tasks SET status='interrupted',run_id=NULL,run_owner=NULL,updated_at=unixepoch() WHERE id=?1", [&task.id],
            ).map_err(storage_error)?;
            None
        }
        (Some(run_id), _) => {
            conn.execute(
                "UPDATE local_tasks SET status='stopping',updated_at=unixepoch() WHERE id=?1",
                [&task.id],
            )
            .map_err(storage_error)?;
            Some(run_id)
        }
        (None, _) => None,
    };
    Ok(run_id)
}

pub(crate) fn bind(db: &Db, run_id: &str, session_id: &str) -> Result<bool, String> {
    let conn = connection(db)?;
    conn.execute(
        "UPDATE local_tasks SET session_id=?2,updated_at=unixepoch() WHERE run_id=?1 AND session_id IS NULL",
        params![run_id, session_id],
    ).map_err(storage_error)?;
    conn.query_row(
        "SELECT EXISTS(SELECT 1 FROM local_tasks WHERE run_id=?1 AND session_id=?2)",
        params![run_id, session_id],
        |row| row.get(0),
    )
    .map_err(storage_error)
}

pub(super) fn waiting(db: &Db, run_id: &str, needs_input: bool) -> Result<bool, String> {
    let (previous, next) = if needs_input {
        ("running", "waiting")
    } else {
        ("waiting", "running")
    };
    connection(db)?
        .execute(
            "UPDATE local_tasks SET status=?3,updated_at=unixepoch() WHERE run_id=?1 AND status=?2",
            params![run_id, previous, next],
        )
        .map(|count| count != 0)
        .map_err(storage_error)
}

pub(super) fn finish(db: &Db, run_id: &str, failed: bool, result: &str) -> Result<bool, String> {
    connection(db)?.execute(
        "UPDATE local_tasks SET status=CASE WHEN status='stopping' THEN 'interrupted' ELSE ?2 END,
         run_id=NULL,run_owner=NULL,result=NULLIF(?3,''),result_run_id=?1,updated_at=unixepoch() WHERE run_id=?1",
        params![run_id, if failed { "failed" } else { "ready" }, result],
    ).map(|count| count != 0).map_err(storage_error)
}

pub(super) fn report_model(db: &Db, run_id: &str, model: &str) -> Result<bool, String> {
    connection(db)?
        .execute(
            "UPDATE local_tasks SET reported_model=?2 WHERE run_id=?1 AND reported_model IS NOT ?2",
            params![run_id, model],
        )
        .map(|count| count != 0)
        .map_err(storage_error)
}

#[cfg(test)]
mod tests;
