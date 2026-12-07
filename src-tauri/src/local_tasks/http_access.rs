use rusqlite::{params, Connection, OptionalExtension};
#[cfg(windows)]
use serde::Serialize;

use super::state::storage_error;
#[cfg(windows)]
use super::{
    policy,
    state::{digest, uuid},
};

pub(super) const TOKEN_PREFIX: &str = "ccgui_";
pub(super) const HASH_PREFIX: &str = "http:";

pub(super) fn migrate(conn: &Connection) -> rusqlite::Result<()> {
    conn.execute_batch(
        "CREATE TABLE IF NOT EXISTS local_task_http (
            singleton INTEGER PRIMARY KEY CHECK(singleton=1),
            enabled INTEGER NOT NULL,
            port INTEGER NOT NULL
        );
        INSERT OR IGNORE INTO local_task_http VALUES(1,0,23942);
        CREATE TABLE IF NOT EXISTS local_task_http_clients (
            id TEXT PRIMARY KEY,
            label TEXT NOT NULL,
            token_hash TEXT NOT NULL UNIQUE
        );",
    )
}

pub(super) fn client_id(conn: &Connection, hash: &str) -> Result<Option<String>, String> {
    conn.query_row(
        "SELECT id FROM local_task_http_clients WHERE token_hash=?1
            AND (SELECT enabled FROM local_task_http WHERE singleton=1)",
        [hash],
        |row| row.get(0),
    )
    .optional()
    .map_err(storage_error)
}

pub(super) fn has_clients(conn: &Connection) -> Result<bool, String> {
    conn.query_row(
        "SELECT EXISTS(SELECT 1 FROM local_task_http_clients)
            AND (SELECT enabled FROM local_task_http WHERE singleton=1)",
        [],
        |row| row.get(0),
    )
    .map_err(storage_error)
}

#[cfg(windows)]
#[derive(Serialize)]
pub(super) struct Client {
    id: String,
    label: String,
    fingerprint: String,
}

#[cfg(windows)]
pub(super) fn settings(conn: &Connection) -> Result<(bool, u16), String> {
    conn.query_row(
        "SELECT enabled,port FROM local_task_http WHERE singleton=1",
        [],
        |row| Ok((row.get(0)?, row.get(1)?)),
    )
    .map_err(storage_error)
}

#[cfg(windows)]
pub(super) fn set(conn: &Connection, enabled: bool, port: u16) -> Result<(), String> {
    conn.execute(
        "UPDATE local_task_http SET enabled=?1, port=?2 WHERE singleton=1",
        params![enabled, port],
    )
    .map_err(storage_error)?;
    Ok(())
}

#[cfg(windows)]
pub(super) fn clients(conn: &Connection) -> Result<Vec<Client>, String> {
    let mut statement = conn.prepare(
        "SELECT id,label,substr(token_hash,1,12) FROM local_task_http_clients ORDER BY label,id",
    ).map_err(storage_error)?;
    let rows = statement
        .query_map([], |row| {
            Ok(Client {
                id: row.get(0)?,
                label: row.get(1)?,
                fingerprint: row.get(2)?,
            })
        })
        .map_err(storage_error)?;
    rows.collect::<Result<Vec<_>, _>>().map_err(storage_error)
}

#[cfg(windows)]
pub(super) fn issue(
    conn: &Connection,
    label: &str,
    replace_id: Option<&str>,
) -> Result<(Client, String), String> {
    if policy::read(conn)?.is_none() {
        return Err("TASK_POLICY_REQUIRED".into());
    }
    let label = label.trim();
    if label.is_empty() || label.chars().count() > 60 || label.chars().any(char::is_control) {
        return Err("TASK_HTTP_CLIENT_NAME_INVALID".into());
    }
    let token = format!("{TOKEN_PREFIX}{}{}", uuid(), uuid());
    let hash = digest(&token);
    let id = if let Some(id) = replace_id {
        let changed = conn
            .execute(
                "UPDATE local_task_http_clients SET token_hash=?1 WHERE id=?2 AND label=?3",
                params![hash, id, label],
            )
            .map_err(storage_error)?;
        if changed == 0 {
            return Err("TASK_HTTP_CLIENT_NOT_FOUND".into());
        }
        id.to_string()
    } else {
        let id = uuid();
        conn.execute(
            "INSERT INTO local_task_http_clients(id,label,token_hash) VALUES(?1,?2,?3)",
            params![id, label, hash],
        )
        .map_err(storage_error)?;
        id
    };
    Ok((
        Client {
            id,
            label: label.to_string(),
            fingerprint: hash[..12].to_string(),
        },
        token,
    ))
}

#[cfg(windows)]
pub(super) fn revoke(conn: &Connection, id: &str) -> Result<(), String> {
    conn.execute("DELETE FROM local_task_http_clients WHERE id=?1", [id])
        .map_err(storage_error)?;
    Ok(())
}
