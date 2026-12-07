use std::collections::BTreeMap;

use rusqlite::{params, Connection, OptionalExtension};
use serde::{Deserialize, Serialize};

use crate::config::LOCAL_PROVIDER_ID;

use super::state::{check_workspace, local_workspace_candidates, storage_error, Selection, Task};

pub(super) const ENGINES: [&str; 5] = ["claude", "codex", "omp", "pi", "opencode"];

pub(crate) fn native_channels(engine: &str) -> bool {
    matches!(engine, "omp" | "pi" | "opencode")
}

pub(super) fn valid_model(model: &str) -> bool {
    !model.is_empty()
        && model.len() <= 256
        && model.trim() == model
        && !model.starts_with('-')
        && !model.chars().any(char::is_control)
}

fn model_channel(model: &str) -> Option<&str> {
    let (channel, name) = model.split_once('/')?;
    (!channel.is_empty() && !name.is_empty() && !name.starts_with('-')).then_some(channel)
}

fn channel_matches_model(engine: &str, channel: &str, model: Option<&str>) -> bool {
    if !native_channels(engine) {
        return true;
    }
    match model {
        None => channel == LOCAL_PROVIDER_ID,
        Some(model) => {
            model_channel(model).is_some_and(|id| channel == LOCAL_PROVIDER_ID || id == channel)
        }
    }
}

#[derive(Clone, Debug, Deserialize, Serialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub(crate) struct Policy {
    pub all_workspaces: bool,
    pub workspace_ids: Vec<String>,
    pub engines: BTreeMap<String, BTreeMap<String, Vec<String>>>,
}

#[derive(Deserialize, Serialize)]
pub(super) struct StoredPolicy {
    pub scope: Policy,
    bindings: BTreeMap<String, String>,
}

impl StoredPolicy {
    pub fn bind(conn: &Connection, mut scope: Policy) -> Result<Self, String> {
        scope.workspace_ids.sort();
        scope.workspace_ids.dedup();
        if scope.engines.is_empty()
            || scope.engines.len() > ENGINES.len()
            || !scope.all_workspaces && scope.workspace_ids.is_empty()
        {
            return Err("INVALID_TASK_POLICY".into());
        }
        let mut bindings = BTreeMap::new();
        if scope.all_workspaces {
            scope.workspace_ids.clear();
        } else {
            let candidates = local_workspace_candidates(conn)?;
            for id in &scope.workspace_ids {
                let path = candidates
                    .iter()
                    .find(|(key, _)| key == id)
                    .map(|(_, path)| path)
                    .ok_or("WORKSPACE_NOT_REGISTERED")?;
                bindings.insert(id.clone(), check_workspace(conn, path)?.1);
            }
        }
        for (engine, channels) in &scope.engines {
            if !ENGINES.contains(&engine.as_str()) || channels.is_empty() || channels.len() > 128 {
                return Err("INVALID_TASK_POLICY".into());
            }
            for (channel, models) in channels {
                if !valid_model(channel)
                    || channel == crate::config::DISABLED_PROVIDER_ID
                    || native_channels(engine) && channel.contains('/')
                    || models.len() > 128
                    || models.iter().any(|model| {
                        !valid_model(model) || !channel_matches_model(engine, channel, Some(model))
                    })
                {
                    return Err("INVALID_TASK_POLICY".into());
                }
            }
        }
        Ok(Self { scope, bindings })
    }

    pub fn workspace_allowed(&self, conn: &Connection, path: &str) -> Result<(), String> {
        let (id, canonical) = check_workspace(conn, path)?;
        if self.scope.all_workspaces || self.bindings.get(&id) == Some(&canonical) {
            Ok(())
        } else {
            Err("TASK_WORKSPACE_NOT_ALLOWED".into())
        }
    }

    pub fn workspace(&self, conn: &Connection, requested: Option<&str>) -> Result<String, String> {
        let candidates = local_workspace_candidates(conn)?;
        let path = if let Some(requested) = requested {
            candidates
                .iter()
                .find(|(id, _)| id == requested)
                .or_else(|| candidates.iter().find(|(_, path)| path == requested))
                .map(|(_, path)| path)
                .ok_or("TASK_WORKSPACE_NOT_ALLOWED")?
        } else {
            let mut eligible = candidates
                .iter()
                .filter(|(id, _)| self.scope.all_workspaces || self.bindings.contains_key(id));
            let (_, path) = eligible.next().ok_or("TASK_WORKSPACE_NOT_ALLOWED")?;
            if eligible.next().is_some() {
                return Err("TASK_WORKSPACE_REQUIRED".into());
            }
            path
        };
        self.workspace_allowed(conn, path)?;
        Ok(path.clone())
    }

    pub fn select(
        &self,
        engine: &str,
        channel: Option<&str>,
        model: Option<&str>,
        defaults: Selection,
    ) -> Result<Selection, String> {
        let channels = self.channels(engine)?;
        let native = native_channels(engine);
        let native_model_channel = model.or(defaults.model.as_deref())
            .and_then(model_channel)
            .filter(|key| native && channels.contains_key(*key));
        let channel = channel
            .or(native_model_channel)
            .or_else(|| {
                channels
                    .contains_key(&defaults.provider_id)
                    .then_some(defaults.provider_id.as_str())
            })
            .or_else(|| {
                (channels.len() == 1)
                    .then(|| channels.keys().next().map(String::as_str))
                    .flatten()
            })
            .ok_or("TASK_CHANNEL_REQUIRED")?;
        let models = channels.get(channel).ok_or("TASK_CHANNEL_NOT_ALLOWED")?;
        let model = match model {
            Some(model) => Some(model),
            None => defaults.model.as_deref()
                .filter(|value| {
                    (native || channel == defaults.provider_id)
                        && (models.is_empty() || models.iter().any(|model| model == value))
                        && channel_matches_model(engine, channel, Some(value))
                })
                .or_else(|| models.first().map(String::as_str)),
        };
        if model.is_none() && !channel_matches_model(engine, channel, None) {
            return Err("TASK_MODEL_REQUIRED".into());
        }
        self.allowed(engine, channel, model)?;
        Ok(Selection {
            provider_id: channel.into(),
            model: model.map(str::to_string),
        })
    }

    fn channels(&self, engine: &str) -> Result<&BTreeMap<String, Vec<String>>, String> {
        self.scope
            .engines
            .get(engine)
            .ok_or_else(|| "TASK_ENGINE_NOT_ALLOWED".into())
    }

    pub fn allowed(&self, engine: &str, channel: &str, model: Option<&str>) -> Result<(), String> {
        let models = self
            .channels(engine)?
            .get(channel)
            .ok_or("TASK_CHANNEL_NOT_ALLOWED")?;
        if !channel_matches_model(engine, channel, model)
            || model.is_some_and(|value| !valid_model(value))
            || !models.is_empty()
                && !model.is_some_and(|value| models.iter().any(|model| model == value))
        {
            return Err("TASK_MODEL_NOT_ALLOWED".into());
        }
        Ok(())
    }

    pub fn authorize(&self, conn: &Connection, task: &Task) -> Result<(), String> {
        self.workspace_allowed(conn, &task.workspace)?;
        self.allowed(&task.engine, &task.provider_id, task.model.as_deref())
    }
}

pub(super) fn migrate(conn: &Connection) -> rusqlite::Result<()> {
    conn.execute_batch(
        "CREATE TABLE IF NOT EXISTS local_task_access (
            singleton INTEGER PRIMARY KEY CHECK (singleton = 1),
            policy TEXT NOT NULL,
            token_hash TEXT UNIQUE
        );",
    )
}

pub(super) fn read(conn: &Connection) -> Result<Option<(StoredPolicy, Option<String>)>, String> {
    let row: Option<(String, Option<String>)> = conn
        .query_row(
            "SELECT policy, token_hash FROM local_task_access WHERE singleton=1",
            [],
            |row| Ok((row.get(0)?, row.get(1)?)),
        )
        .optional()
        .map_err(storage_error)?;
    row.map(|(serialized, hash)| {
        let policy = serde_json::from_str(&serialized).map_err(|_| "TASK_STORAGE_ERROR")?;
        Ok((policy, hash))
    })
    .transpose()
}

pub(super) fn save(conn: &Connection, scope: Policy) -> Result<(), String> {
    let policy = StoredPolicy::bind(conn, scope)?;
    conn.execute(
        "INSERT INTO local_task_access(singleton,policy) VALUES(1,?1)
         ON CONFLICT(singleton) DO UPDATE SET policy=excluded.policy",
        [serde_json::to_string(&policy).map_err(|_| "TASK_STORAGE_ERROR")?],
    )
    .map_err(storage_error)?;
    Ok(())
}

pub(super) fn set_key(conn: &Connection, hash: Option<&str>) -> Result<(), String> {
    let changed = conn
        .execute(
            "UPDATE local_task_access SET token_hash=?1 WHERE singleton=1",
            params![hash],
        )
        .map_err(storage_error)?;
    if changed == 0 && hash.is_some() {
        return Err("TASK_POLICY_REQUIRED".into());
    }
    conn.execute(
        "UPDATE local_task_grants SET token_hash=NULL WHERE token_hash IS NOT NULL",
        [],
    )
    .map_err(storage_error)?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn selects_enabled_engines_together_and_keeps_native_provider_ids_exact() {
        let connection = Connection::open_in_memory().unwrap();
        let policy = StoredPolicy::bind(
            &connection,
            Policy {
                all_workspaces: true,
                workspace_ids: Vec::new(),
                engines: ENGINES
                    .into_iter()
                    .map(|engine| {
                        let (channel, models) = if native_channels(engine) {
                            ("provider", vec!["provider/model".into()])
                        } else {
                            (LOCAL_PROVIDER_ID, vec!["desktop-model".into()])
                        };
                        (engine.into(), BTreeMap::from([(channel.into(), models)]))
                    })
                    .collect(),
            },
        )
        .unwrap();
        let defaults = || Selection {
            provider_id: LOCAL_PROVIDER_ID.into(),
            model: None,
        };
        for engine in ENGINES {
            let selection = policy.select(engine, None, None, defaults()).unwrap();
            if native_channels(engine) {
                assert_eq!(selection.provider_id, "provider");
                assert_eq!(selection.model.as_deref(), Some("provider/model"));
                for invalid in ["model", "other/model", "provider/different"] {
                    assert_eq!(
                        policy
                            .allowed(engine, "provider", Some(invalid))
                            .unwrap_err(),
                        "TASK_MODEL_NOT_ALLOWED"
                    );
                }
            } else {
                assert_eq!(selection.provider_id, LOCAL_PROVIDER_ID);
                assert_eq!(selection.model.as_deref(), Some("desktop-model"));
            }
        }
    }
}
