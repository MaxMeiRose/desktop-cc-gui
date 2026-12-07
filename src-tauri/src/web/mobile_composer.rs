use std::collections::HashSet;

use serde::{Deserialize, Serialize};
use serde_json::Value;

use crate::chat_session::TurnRequest;
use crate::engine::{self, models::EngineCatalog, plan_review::PlanApproval, Engine};

const EFFORT_LEVELS: &[&str] = &["low", "medium", "high", "xhigh", "max", "ultra"];

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct Args {
    engine: String,
    workspace_path: String,
    session_id: Option<String>,
    provider_id: Option<String>,
    #[serde(default)]
    include_models: bool,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct Options {
    mobile_permission_mode: &'static str,
    efforts: &'static [&'static str],
    permissions: Vec<&'static str>,
    models: Vec<ModelChoice>,
}

#[derive(Serialize)]
struct ModelChoice {
    id: String,
    label: String,
}

fn permissions(engine: &str, driver: &dyn Engine, existing: bool) -> Vec<&'static str> {
    driver
        .supported_permissions()
        .iter()
        .copied()
        .filter(|mode| {
            *mode != "plan"
                || (!matches!(driver.plan_approval(), PlanApproval::Unavailable { .. })
                    && !(engine == "omp" && existing))
        })
        .collect()
}

pub(super) fn validate_permission(request: &TurnRequest) -> Result<(), String> {
    let Some(required) = request.permission.as_deref() else {
        return Ok(());
    };
    let driver = engine::engine_by_id(&request.engine).ok_or("unknown engine")?;
    if permissions(
        &request.engine,
        driver.as_ref(),
        request.session_id.is_some(),
    )
    .contains(&required)
    {
        Ok(())
    } else {
        Err("MOBILE_COMPOSER_PERMISSION_UNAVAILABLE".into())
    }
}

pub(super) async fn get(
    state: tauri::State<'_, crate::AppState>,
    args: Args,
) -> Result<Options, String> {
    crate::config::ensure_engine_enabled(&args.engine)?;
    let (mobile_permission_mode, efforts, permissions) = {
        let driver = engine::engine_by_id(&args.engine).ok_or("unknown engine")?;
        (
            driver.resolve_permission(None),
            if driver.supports_effort() {
                EFFORT_LEVELS
            } else {
                &[]
            },
            permissions(&args.engine, driver.as_ref(), args.session_id.is_some()),
        )
    };
    let models = if args.include_models {
        let current = match args.session_id.as_deref() {
            Some(id) => crate::history::reader::session_meta_by_id(&state.db, &args.engine, id)?
                .and_then(|session| session.model),
            None => None,
        };
        let catalog = engine::models::list_engine_models(
            state,
            args.engine.clone(),
            Some(args.workspace_path),
            None,
        )
        .await
        .ok();
        let (provider, custom) = if catalog.as_ref().is_some_and(|catalog| catalog.remote) {
            (None, Vec::new())
        } else {
            let config = crate::config::read_config()?;
            let section = config.section(&args.engine).ok_or("unknown engine")?;
            let id = args.provider_id.as_deref().or(section.current.as_deref());
            let provider = match id {
                Some(id)
                    if !id.is_empty()
                        && id != crate::config::LOCAL_PROVIDER_ID
                        && id != crate::config::LEGACY_LOCAL_CONFIG_TOML_ID =>
                {
                    crate::config::find_provider(section, id)?.map(|(_, provider)| provider.clone())
                }
                _ => None,
            };
            let custom = crate::settings::read_settings()
                .unwrap_or_default()
                .custom_models
                .remove(&args.engine)
                .unwrap_or_default();
            (provider, custom)
        };
        model_choices(&args.engine, catalog, provider.as_ref(), custom, current)
    } else {
        Vec::new()
    };
    Ok(Options {
        mobile_permission_mode,
        efforts,
        permissions,
        models,
    })
}

fn model_choices(
    engine: &str,
    catalog: Option<EngineCatalog>,
    provider: Option<&Value>,
    custom: Vec<String>,
    current: Option<String>,
) -> Vec<ModelChoice> {
    let remote = catalog.as_ref().is_some_and(|catalog| catalog.remote);
    let catalog = catalog.map(|catalog| catalog.models).unwrap_or_default();
    let provider = provider.filter(|_| !remote);
    let configured = provider
        .and_then(|channel| {
            crate::provider_files::safe_provider_probe_config(engine, channel).configured_model
        })
        .map(|id| {
            let suffix = format!("/{id}");
            let mut candidates = catalog.iter().filter(|model| model.id.ends_with(&suffix));
            match (id.contains('/'), candidates.next(), candidates.next()) {
                (false, Some(model), None) => model.id.clone(),
                _ => id,
            }
        });
    let mut seen = HashSet::new();
    configured
        .into_iter()
        .chain(catalog.iter().map(|model| model.id.clone()))
        .chain(custom.into_iter().chain(current).filter(|_| !remote))
        .filter(|id| !id.trim().is_empty() && seen.insert(id.clone()))
        .map(|id| {
            let native = catalog
                .iter()
                .find(|model| model.id == id)
                .and_then(|model| model.name.as_deref());
            let mapped = provider
                .filter(|_| engine == "claude")
                .and_then(|channel| claude_alias_label(channel, &id));
            let label = mapped.or(native).unwrap_or(&id).to_owned();
            ModelChoice { id, label }
        })
        .collect()
}

fn claude_alias_label<'a>(provider: &'a Value, selector: &str) -> Option<&'a str> {
    let alias = selector.strip_suffix("[1m]").unwrap_or(selector);
    if !matches!(alias, "opus" | "sonnet" | "haiku" | "fable") {
        return None;
    }
    let key = format!(
        "/settingsConfig/env/ANTHROPIC_DEFAULT_{}_MODEL",
        alias.to_uppercase()
    );
    provider
        .pointer(&key)
        .and_then(Value::as_str)
        .filter(|model| !model.trim().is_empty())
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::engine::models::EngineModel;
    use serde_json::json;

    fn catalog(remote: bool, ids: &[&str]) -> EngineCatalog {
        EngineCatalog {
            models: ids
                .iter()
                .map(|id| EngineModel {
                    id: (*id).to_owned(),
                    name: None,
                    description: None,
                    provider: String::new(),
                    context_window: None,
                })
                .collect(),
            authoritative: true,
            remote,
        }
    }

    #[test]
    fn composer_model_choices_project_only_labels_and_selector_ids() {
        let provider = json!({"settingsConfig": {"env": {"ANTHROPIC_MODEL": "channel-model",
            "ANTHROPIC_AUTH_TOKEN": "secret", "ANTHROPIC_DEFAULT_OPUS_MODEL": "mapped-opus"}}});
        let options = model_choices(
            "claude",
            Some(catalog(false, &["opus", "channel-model"])),
            Some(&provider),
            vec!["custom".into()],
            Some("current".into()),
        );
        let value = serde_json::to_value(options).unwrap();
        assert_eq!(
            value[0],
            json!({"id":"channel-model","label":"channel-model"})
        );
        assert_eq!(
            value
                .as_array()
                .unwrap()
                .iter()
                .filter(|row| row["id"] == "channel-model")
                .count(),
            1
        );
        assert!(value
            .as_array()
            .unwrap()
            .contains(&json!({"id":"opus","label":"mapped-opus"})));
        assert!(!value.to_string().contains("secret"));
    }

    #[test]
    fn remote_catalog_keeps_only_the_workspace_cli_models() {
        let provider = json!({"model":"channel-model"});
        let options = model_choices(
            "codex",
            Some(catalog(true, &["remote"])),
            Some(&provider),
            vec!["custom".into()],
            Some("local".into()),
        );
        assert_eq!(
            serde_json::to_value(options).unwrap(),
            json!([{"id":"remote","label":"remote"}])
        );
    }

    #[test]
    fn permissions_exclude_modes_the_existing_session_cannot_run() {
        let omp = engine::engine_by_id("omp").unwrap();
        assert!(!permissions("omp", omp.as_ref(), true).contains(&"plan"));
        let codex = engine::engine_by_id("codex").unwrap();
        assert!(permissions("codex", codex.as_ref(), true).contains(&"auto"));
        let request: TurnRequest =
            serde_json::from_value(json!({"engine":"omp","workspacePath":"D:/work",
            "sessionId":"session","prompt":"continue","permission":"plan"}))
            .unwrap();
        assert_eq!(
            validate_permission(&request).unwrap_err(),
            "MOBILE_COMPOSER_PERMISSION_UNAVAILABLE"
        );
    }
}
