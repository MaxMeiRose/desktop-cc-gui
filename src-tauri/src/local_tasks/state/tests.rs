use std::{collections::BTreeMap, fs, path::PathBuf};

use super::*;

const REQUEST_ID: &str = "create-task";
const TITLE: &str = "Review changes";
const PROMPT: &str = "Summarize the pending changes.";
const SESSION_ID: &str = "session-1";
const TEST_CHANNEL: &str = "test-channel";
const TEST_MODEL: &str = "test-model";
const CODEX_TARGET: Target<'static> = Target::Create {
    engine: "codex",
    model: None,
    workspace: None,
    channel: None,
};

struct Scratch(PathBuf);

impl Scratch {
    fn new() -> Self {
        let path = std::env::temp_dir().join(format!("ccgui-local-task-test-{}", Uuid::new_v4()));
        fs::create_dir(&path).unwrap();
        Self(path)
    }

    fn open_db(&self) -> Db {
        Db::open_at(&self.0.join("app.db")).unwrap()
    }

    fn register_workspace(&self, db: &Db, name: &str) -> String {
        let path = self.0.join(name);
        fs::create_dir(&path).unwrap();
        let workspace = path.to_str().expect("UTF-8 test workspace path").to_owned();
        db.0.lock()
            .execute(
                "INSERT INTO workspaces(id, path, name) VALUES(?1, ?2, ?1)",
                params![name, workspace],
            )
            .unwrap();
        workspace
    }

    fn register_and_grant(&self, db: &Db, name: &str, allow_write: bool) -> (String, String) {
        let workspace = self.register_workspace(db, name);
        let token = grant(db, &workspace, allow_write).unwrap();
        (workspace, token)
    }
}

impl Drop for Scratch {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.0);
    }
}

fn select_local_provider(_engine: &str, model: Option<&str>) -> Result<Selection, String> {
    Ok(Selection {
        provider_id: crate::config::LOCAL_PROVIDER_ID.into(),
        model: model.map(str::to_owned),
    })
}

fn unexpected_provider_selection(_: &str, _: Option<&str>) -> Result<Selection, String> {
    panic!("provider selection is only expected on initial creation")
}

fn prepare_new_task(db: &Db, token: &str) -> (Task, RunPermit) {
    let (task, permit) = bot_prepare(
        db,
        token,
        CODEX_TARGET,
        REQUEST_ID,
        TITLE,
        PROMPT,
        select_local_provider,
    )
    .unwrap();
    (task, permit.expect("new request should reserve a run"))
}

fn desktop_scope(workspace_ids: &[&str]) -> Policy {
    Policy {
        all_workspaces: false,
        workspace_ids: workspace_ids.iter().map(|&id| id.to_owned()).collect(),
        engines: BTreeMap::from([(
            "codex".into(),
            BTreeMap::from([(TEST_CHANNEL.into(), vec![TEST_MODEL.into()])]),
        )]),
    }
}

#[test]
fn legacy_task_upgrade_preserves_tasks_with_or_without_request_history() {
    for has_requests in [false, true] {
        let scratch = Scratch::new();
        let legacy = Connection::open(scratch.0.join("app.db")).unwrap();
        legacy
            .execute_batch(
                "CREATE TABLE local_task_grants (
                    workspace TEXT PRIMARY KEY, canonical_workspace TEXT NOT NULL,
                    token_hash TEXT UNIQUE, allow_write INTEGER NOT NULL
                );
                INSERT INTO local_task_grants VALUES ('workspace', 'workspace', NULL, 0);
                CREATE TABLE local_tasks (
                    id TEXT PRIMARY KEY, workspace TEXT NOT NULL REFERENCES local_task_grants(workspace),
                    title TEXT NOT NULL, session_id TEXT UNIQUE, controller TEXT NOT NULL,
                    revision INTEGER NOT NULL, status TEXT NOT NULL, run_id TEXT UNIQUE,
                    run_owner TEXT, result TEXT, updated_at INTEGER NOT NULL
                );
                INSERT INTO local_tasks VALUES (
                    'legacy', 'workspace', 'Previous task', 'session-1', 'human',
                    3, 'ready', NULL, NULL, 'Previous result', 19
                );",
            )
            .unwrap();
        if has_requests {
            legacy
                .execute_batch(
                    "CREATE TABLE local_task_requests (
                        workspace TEXT NOT NULL, request_id TEXT NOT NULL, fingerprint TEXT NOT NULL,
                        task_id TEXT NOT NULL REFERENCES local_tasks(id), PRIMARY KEY (workspace, request_id)
                    );
                    INSERT INTO local_task_requests VALUES ('workspace', 'request-1', 'fingerprint', 'legacy');",
                )
                .unwrap();
        }
        drop(legacy);

        for _ in 0..2 {
            let db = scratch.open_db();
            let task = get(&db, "legacy").unwrap();
            assert_eq!(task.engine, "codex");
            assert_eq!(task.provider_id, crate::config::LOCAL_PROVIDER_ID);
            assert_eq!(task.session_id.as_deref(), Some(SESSION_ID));
            assert_eq!(task.revision, 3);
            assert_eq!(task.result.as_deref(), Some("Previous result"));
            let request = db.0.lock().query_row(
                "SELECT fingerprint, task_id FROM local_task_requests WHERE workspace='workspace' AND request_id='request-1'",
                [],
                |row| Ok((row.get::<_, String>(0)?, row.get::<_, String>(1)?)),
            ).optional().unwrap();
            assert_eq!(
                request,
                has_requests.then(|| ("fingerprint".to_owned(), "legacy".to_owned()))
            );
        }
    }
}

#[test]
fn bot_requests_are_idempotent_and_reject_changed_payloads() {
    let scratch = Scratch::new();
    let db = scratch.open_db();
    let (_, token) = scratch.register_and_grant(&db, "workspace", false);
    let (task, permit) = prepare_new_task(&db, &token);

    let (retry, replay) = bot_prepare(
        &db,
        &token,
        CODEX_TARGET,
        REQUEST_ID,
        TITLE,
        PROMPT,
        unexpected_provider_selection,
    )
    .unwrap();
    assert_eq!(retry.id, task.id);
    assert_eq!(retry.run_id.as_deref(), Some(permit.run_id.as_str()));
    assert!(replay.is_none());

    for (target, title, prompt) in [
        (CODEX_TARGET, "Different title", PROMPT),
        (CODEX_TARGET, TITLE, "Different prompt"),
        (
            Target::Continue {
                task_id: &task.id,
                revision: task.revision,
            },
            TITLE,
            PROMPT,
        ),
    ] {
        assert_eq!(
            bot_prepare(
                &db,
                &token,
                target,
                REQUEST_ID,
                title,
                prompt,
                unexpected_provider_selection,
            )
            .err()
            .as_deref(),
            Some("TASK_REQUEST_ID_REUSED")
        );
    }

    let tasks = list(&db).unwrap();
    assert_eq!(tasks.len(), 1);
    assert_eq!(tasks[0].run_id.as_deref(), Some(permit.run_id.as_str()));
    assert_eq!(tasks[0].title, TITLE);
}

#[test]
fn bot_request_ids_reject_changes_to_the_engine_or_model() {
    let scratch = Scratch::new();
    let db = scratch.open_db();
    let (_, token) = scratch.register_and_grant(&db, "workspace", false);
    let requested_model = Some("test-model");
    let (task, _) = bot_prepare(
        &db,
        &token,
        Target::Create {
            engine: "codex",
            model: requested_model,
            workspace: None,
            channel: None,
        },
        REQUEST_ID,
        TITLE,
        PROMPT,
        |engine, model| {
            assert_eq!(engine, "codex");
            assert_eq!(model, requested_model);
            select_local_provider(engine, model)
        },
    )
    .unwrap();
    assert_eq!(task.engine, "codex");
    assert_eq!(task.provider_id, crate::config::LOCAL_PROVIDER_ID);
    assert_eq!(task.model.as_deref(), requested_model);

    for (engine, model) in [("codex", Some("other-model")), ("claude", requested_model)] {
        assert_eq!(
            bot_prepare(
                &db,
                &token,
                Target::Create {
                    engine,
                    model,
                    workspace: None,
                    channel: None,
                },
                REQUEST_ID,
                TITLE,
                PROMPT,
                unexpected_provider_selection,
            )
            .err()
            .as_deref(),
            Some("TASK_REQUEST_ID_REUSED")
        );
    }
    assert_eq!(list(&db).unwrap().len(), 1);
}

#[test]
fn native_session_ids_are_scoped_by_engine() {
    let scratch = Scratch::new();
    let db = scratch.open_db();
    let (_, token) = scratch.register_and_grant(&db, "workspace", false);
    let (codex, codex_run) = prepare_new_task(&db, &token);
    claim(&db, &codex_run, None, &codex_run.run_id).unwrap();
    assert!(bind(&db, &codex_run.run_id, SESSION_ID).unwrap());
    assert_eq!(
        reject_unscoped(&db, None, SESSION_ID).unwrap_err(),
        "MANAGED_TASK_CONTROL_REQUIRED"
    );
    reject_unscoped(&db, Some("claude"), SESSION_ID).unwrap();
    assert!(finish(&db, &codex_run.run_id, false, "Codex turn complete").unwrap());

    let (claude, claude_run) = bot_prepare(
        &db,
        &token,
        Target::Create {
            engine: "claude",
            model: None,
            workspace: None,
            channel: None,
        },
        "create-claude-task",
        TITLE,
        PROMPT,
        select_local_provider,
    )
    .unwrap();
    let claude_run = claude_run.expect("new request should reserve a run");
    claim(&db, &claude_run, None, &claude_run.run_id).unwrap();
    assert!(bind(&db, &claude_run.run_id, SESSION_ID).unwrap());

    for (task_id, engine) in [(&codex.id, "codex"), (&claude.id, "claude")] {
        let task = get(&db, task_id).unwrap();
        assert_eq!(task.engine, engine);
        assert_eq!(task.session_id.as_deref(), Some(SESSION_ID));
        assert_eq!(
            reject_unscoped(&db, Some(engine), SESSION_ID).unwrap_err(),
            "MANAGED_TASK_CONTROL_REQUIRED"
        );
    }
}

#[test]
fn takeover_invalidates_a_queued_bot_run_and_handoff_requires_an_idle_task() {
    let scratch = Scratch::new();
    let db = scratch.open_db();
    let (_, token) = scratch.register_and_grant(&db, "workspace", false);
    let (task, initial) = prepare_new_task(&db, &token);
    claim(&db, &initial, None, &initial.run_id).unwrap();
    assert!(bind(&db, &initial.run_id, SESSION_ID).unwrap());
    assert!(finish(&db, &initial.run_id, false, "Initial turn complete").unwrap());

    let (queued_task, queued) = bot_prepare(
        &db,
        &token,
        Target::Continue {
            task_id: &task.id,
            revision: task.revision,
        },
        "queued-follow-up",
        TITLE,
        "Review the remaining changes.",
        unexpected_provider_selection,
    )
    .unwrap();
    let queued = queued.expect("follow-up should reserve a run");
    assert_eq!(queued_task.status, "starting");
    assert_eq!(queued_task.run_owner, Some(Controller::Bot));

    let taken = control(&db, &task.id, queued_task.revision, Controller::Human).unwrap();
    assert_eq!(taken.controller, Controller::Human);
    assert_eq!(taken.revision, queued_task.revision + 1);
    assert_eq!(taken.session_id.as_deref(), Some(SESSION_ID));
    assert_eq!(taken.status, "interrupted");
    assert!(taken.run_id.is_none());
    assert!(taken.run_owner.is_none());
    assert!(claim(&db, &queued, Some(SESSION_ID), &queued.run_id).is_err());
    assert_eq!(
        bot_prepare(
            &db,
            &token,
            Target::Continue {
                task_id: &task.id,
                revision: taken.revision,
            },
            "follow-up-during-takeover",
            TITLE,
            PROMPT,
            unexpected_provider_selection,
        )
        .err()
        .as_deref(),
        Some("HUMAN_IN_CONTROL")
    );

    let human = human_prepare(&db, &task.id, taken.revision, "human-turn".into()).unwrap();
    claim(&db, &human, Some(SESSION_ID), &human.run_id).unwrap();
    assert_eq!(
        human_prepare(&db, &task.id, taken.revision, "another-human-turn".into())
            .err()
            .as_deref(),
        Some("TURN_IN_PROGRESS")
    );
    assert_eq!(
        control(&db, &task.id, taken.revision, Controller::Bot).unwrap_err(),
        "TURN_IN_PROGRESS"
    );
    assert_eq!(
        get(&db, &task.id).unwrap().run_id.as_deref(),
        Some(human.run_id.as_str())
    );
    assert!(finish(&db, &human.run_id, false, "Human turn complete").unwrap());

    let handed_back = control(&db, &task.id, taken.revision, Controller::Bot).unwrap();
    assert_eq!(handed_back.controller, Controller::Bot);
    assert_eq!(handed_back.revision, taken.revision + 1);
    assert!(claim(&db, &queued, Some(SESSION_ID), &queued.run_id).is_err());
    let (_, resumed) = bot_prepare(
        &db,
        &token,
        Target::Continue {
            task_id: &task.id,
            revision: handed_back.revision,
        },
        "follow-up-after-handoff",
        TITLE,
        PROMPT,
        unexpected_provider_selection,
    )
    .unwrap();
    let resumed = resumed.expect("handoff should allow a new Bot run");
    assert_ne!(resumed.run_id, queued.run_id);
    claim(&db, &resumed, Some(SESSION_ID), &resumed.run_id).unwrap();
}

#[test]
fn bot_grants_and_request_ids_are_scoped_to_each_workspace() {
    let scratch = Scratch::new();
    let db = scratch.open_db();
    let (first_workspace, first_token) = scratch.register_and_grant(&db, "first", false);
    let (second_workspace, second_token) = scratch.register_and_grant(&db, "second", true);
    let (first, first_run) = prepare_new_task(&db, &first_token);
    assert_eq!(first.workspace, first_workspace);
    assert!(!first_run.allow_write);
    claim(&db, &first_run, None, &first_run.run_id).unwrap();

    assert_eq!(
        bot_get(&db, &second_token, &first.id).unwrap_err(),
        "TASK_NOT_FOUND"
    );
    assert_eq!(
        bot_prepare(
            &db,
            &second_token,
            Target::Continue {
                task_id: &first.id,
                revision: first.revision,
            },
            "foreign-task",
            TITLE,
            PROMPT,
            unexpected_provider_selection,
        )
        .err()
        .as_deref(),
        Some("TASK_NOT_FOUND")
    );
    assert_eq!(
        interrupt(&db, Some(&second_token), &first.id, first.revision).unwrap_err(),
        "TASK_NOT_FOUND"
    );
    assert_eq!(
        bot_prepare(
            &db,
            &second_token,
            CODEX_TARGET,
            REQUEST_ID,
            TITLE,
            PROMPT,
            select_local_provider,
        )
        .err()
        .as_deref(),
        Some("BOT_CAPACITY_REACHED")
    );
    assert_eq!(
        bot_get(&db, &first_token, &first.id).unwrap().status,
        "running"
    );
    assert!(finish(&db, &first_run.run_id, false, "First turn complete").unwrap());

    let (second, second_run) = prepare_new_task(&db, &second_token);
    assert_ne!(second.id, first.id);
    assert_eq!(second.workspace, second_workspace);
    assert!(second_run.allow_write);
    assert_eq!(
        bot_get(&db, &first_token, &second.id).unwrap_err(),
        "TASK_NOT_FOUND"
    );
    assert_eq!(list(&db).unwrap().len(), 2);
}

#[test]
fn recreating_a_workspace_at_the_same_path_invalidates_its_old_token() {
    let scratch = Scratch::new();
    let db = scratch.open_db();
    let (workspace, token) = scratch.register_and_grant(&db, "workspace", false);
    let (task, permit) = prepare_new_task(&db, &token);
    assert!(is_granted(&db, &workspace).unwrap());
    assert_eq!(bot_get(&db, &token, &task.id).unwrap().id, task.id);

    {
        let conn = db.0.lock();
        assert_eq!(
            conn.execute("DELETE FROM workspaces WHERE id=?1", ["workspace"])
                .unwrap(),
            1
        );
        conn.execute(
            "INSERT INTO workspaces(id, path, name) VALUES(?1, ?2, ?3)",
            params!["recreated-workspace", workspace, "workspace"],
        )
        .unwrap();
    }

    assert!(!is_granted(&db, &workspace).unwrap());
    assert_eq!(
        bot_get(&db, &token, &task.id).unwrap_err(),
        "TASK_UNAUTHORIZED"
    );
    assert_eq!(
        bot_prepare(
            &db,
            &token,
            CODEX_TARGET,
            REQUEST_ID,
            TITLE,
            PROMPT,
            unexpected_provider_selection,
        )
        .err()
        .as_deref(),
        Some("TASK_UNAUTHORIZED")
    );
    assert_eq!(
        claim(&db, &permit, None, &permit.run_id).unwrap_err(),
        "TASK_AUTHORIZATION_CHANGED"
    );
}

#[test]
fn restart_interrupts_queued_and_running_tasks_without_replaying_requests() {
    for was_running in [false, true] {
        let scratch = Scratch::new();
        let db = scratch.open_db();
        let (_, token) = scratch.register_and_grant(&db, "workspace", false);
        let (task, permit) = prepare_new_task(&db, &token);
        if was_running {
            claim(&db, &permit, None, &permit.run_id).unwrap();
            assert!(bind(&db, &permit.run_id, SESSION_ID).unwrap());
        }
        drop(db);

        let db = scratch.open_db();
        recover(&db).unwrap();
        let restored = bot_get(&db, &token, &task.id).unwrap();
        let expected_session = was_running.then_some(SESSION_ID);
        assert_eq!(restored.status, "interrupted");
        assert_eq!(restored.session_id.as_deref(), expected_session);
        assert!(restored.run_id.is_none());
        assert!(restored.run_owner.is_none());
        assert!(claim(&db, &permit, expected_session, &permit.run_id).is_err());
        assert!(!finish(&db, &permit.run_id, false, "Late completion").unwrap());

        let (retry, replay) = bot_prepare(
            &db,
            &token,
            CODEX_TARGET,
            REQUEST_ID,
            TITLE,
            PROMPT,
            unexpected_provider_selection,
        )
        .unwrap();
        assert_eq!(retry.id, task.id);
        assert_eq!(retry.status, "interrupted");
        assert!(replay.is_none());
        assert_eq!(list(&db).unwrap().len(), 1);
    }
}

#[test]
fn revoke_disables_the_token_and_invalidates_its_queued_bot_run() {
    let scratch = Scratch::new();
    let db = scratch.open_db();
    let (workspace, token) = scratch.register_and_grant(&db, "workspace", false);
    let (other_workspace, other_token) = scratch.register_and_grant(&db, "other", true);
    let (task, permit) = prepare_new_task(&db, &token);

    assert!(is_granted(&db, &workspace).unwrap());
    revoke(&db, &workspace).unwrap();
    assert!(!is_granted(&db, &workspace).unwrap());
    assert!(is_granted(&db, &other_workspace).unwrap());
    assert_eq!(
        bot_get(&db, &token, &task.id).unwrap_err(),
        "TASK_UNAUTHORIZED"
    );
    assert_eq!(
        bot_prepare(
            &db,
            &token,
            CODEX_TARGET,
            REQUEST_ID,
            TITLE,
            PROMPT,
            unexpected_provider_selection,
        )
        .err()
        .as_deref(),
        Some("TASK_UNAUTHORIZED")
    );

    let revoked = get(&db, &task.id).unwrap();
    assert_eq!(revoked.status, "interrupted");
    assert!(revoked.run_id.is_none());
    assert!(revoked.run_owner.is_none());
    assert!(claim(&db, &permit, None, &permit.run_id).is_err());

    let (other_task, _) = prepare_new_task(&db, &other_token);
    assert_eq!(other_task.workspace, other_workspace);
}

#[test]
fn desktop_key_claims_tasks_in_both_selected_workspaces() {
    let scratch = Scratch::new();
    let db = scratch.open_db();
    let first = scratch.register_workspace(&db, "first");
    let second = scratch.register_workspace(&db, "second");
    save_access(&db, desktop_scope(&["first", "second"])).unwrap();
    let token = rotate_access(&db).unwrap();

    let target = |selector| Target::Create {
        engine: "codex",
        model: Some(TEST_MODEL),
        workspace: Some(selector),
        channel: Some(TEST_CHANNEL),
    };
    for (request_id, selector, workspace) in [
        (REQUEST_ID, "first", first.as_str()),
        ("create-other-task", second.as_str(), second.as_str()),
    ] {
        let (task, permit) = bot_prepare(
            &db,
            &token,
            target(selector),
            request_id,
            TITLE,
            PROMPT,
            select_local_provider,
        )
        .unwrap();
        assert_eq!(task.workspace, workspace);
        assert_eq!(task.engine, "codex");
        assert_eq!(task.provider_id, TEST_CHANNEL);
        assert_eq!(task.model.as_deref(), Some(TEST_MODEL));
        assert!(task.desktop_permissions);

        let permit = permit.unwrap();
        assert!(!permit.allow_write);
        claim(&db, &permit, None, &permit.run_id).unwrap();
        assert_eq!(bot_get(&db, &token, &task.id).unwrap().status, "running");
        assert!(finish(&db, &permit.run_id, false, "Review complete").unwrap());
    }
    assert_eq!(
        bot_prepare(&db, &token, target(&second), REQUEST_ID, TITLE, PROMPT, unexpected_provider_selection)
            .err().as_deref(),
        Some("TASK_REQUEST_ID_REUSED"),
    );
    assert_eq!(list(&db).unwrap().len(), 2);
}

#[test]
fn desktop_key_rejects_unlisted_engine_channel_model_and_workspace() {
    let scratch = Scratch::new();
    let db = scratch.open_db();
    for workspace in ["first", "second", "excluded"] {
        scratch.register_workspace(&db, workspace);
    }
    save_access(&db, desktop_scope(&["first", "second"])).unwrap();
    let token = rotate_access(&db).unwrap();

    for (engine, channel, model, workspace, expected) in [
        (
            "claude",
            TEST_CHANNEL,
            TEST_MODEL,
            Some("first"),
            "TASK_ENGINE_NOT_ALLOWED",
        ),
        (
            "codex",
            "other-channel",
            TEST_MODEL,
            Some("first"),
            "TASK_CHANNEL_NOT_ALLOWED",
        ),
        (
            "codex",
            TEST_CHANNEL,
            "other-model",
            Some("first"),
            "TASK_MODEL_NOT_ALLOWED",
        ),
        (
            "codex",
            TEST_CHANNEL,
            TEST_MODEL,
            Some("excluded"),
            "TASK_WORKSPACE_NOT_ALLOWED",
        ),
        (
            "codex",
            TEST_CHANNEL,
            TEST_MODEL,
            None,
            "TASK_WORKSPACE_REQUIRED",
        ),
    ] {
        assert_eq!(
            bot_prepare(
                &db,
                &token,
                Target::Create {
                    engine,
                    model: Some(model),
                    workspace,
                    channel: Some(channel),
                },
                REQUEST_ID,
                TITLE,
                PROMPT,
                select_local_provider,
            )
            .err()
            .as_deref(),
            Some(expected),
            "{engine}/{channel}/{model} in {workspace:?}"
        );
    }
    assert!(list(&db).unwrap().is_empty());
}

#[test]
fn rotating_desktop_key_rejects_the_old_key_and_queued_claim() {
    let scratch = Scratch::new();
    let db = scratch.open_db();
    scratch.register_workspace(&db, "first");
    save_access(&db, desktop_scope(&["first"])).unwrap();
    let old_token = rotate_access(&db).unwrap();
    let (task, permit) = prepare_new_task(&db, &old_token);
    let new_token = rotate_access(&db).unwrap();

    assert_eq!(
        bot_get(&db, &old_token, &task.id).unwrap_err(),
        "TASK_UNAUTHORIZED"
    );
    assert_eq!(
        bot_prepare(
            &db,
            &old_token,
            CODEX_TARGET,
            REQUEST_ID,
            TITLE,
            PROMPT,
            unexpected_provider_selection,
        )
        .err()
        .as_deref(),
        Some("TASK_UNAUTHORIZED")
    );
    assert_eq!(
        claim(&db, &permit, None, &permit.run_id).unwrap_err(),
        "TASK_AUTHORIZATION_CHANGED"
    );
    assert_eq!(
        bot_get(&db, &new_token, &task.id).unwrap().status,
        "starting"
    );
}

#[test]
fn saved_desktop_scope_preserves_legacy_grant_and_request_replay() {
    let scratch = Scratch::new();
    let db = scratch.open_db();
    let (workspace, token) = scratch.register_and_grant(&db, "legacy", true);
    scratch.register_workspace(&db, "desktop");
    save_access(&db, desktop_scope(&["desktop"])).unwrap();

    let (task, permit) = prepare_new_task(&db, &token);
    assert_eq!(task.workspace, workspace);
    assert!(!task.desktop_permissions);
    assert!(permit.allow_write);
    claim(&db, &permit, None, &permit.run_id).unwrap();

    let legacy_payload =
        serde_json::json!([{"Create": {"engine": "codex", "model": null}}, TITLE, PROMPT]);
    {
        let conn = db.0.lock();
        assert_eq!(conn.execute(
            "INSERT INTO local_task_requests
             SELECT ?1,request_id,fingerprint,task_id FROM local_task_client_requests
             WHERE request_id=?2 AND fingerprint=?3",
            params![workspace, REQUEST_ID, digest(&legacy_payload.to_string())],
        ).unwrap(), 1);
        conn.execute("DELETE FROM local_task_client_requests", []).unwrap();
    }

    let (replay, replay_permit) = bot_prepare(
        &db,
        &token,
        CODEX_TARGET,
        REQUEST_ID,
        TITLE,
        PROMPT,
        unexpected_provider_selection,
    )
    .unwrap();
    assert_eq!(replay.id, task.id);
    assert!(replay_permit.is_none());
}

#[cfg(windows)]
#[test]
fn http_request_replays_keep_the_original_workspace_and_client_across_rotation() {
    for legacy_request in [false, true] {
        let scratch = Scratch::new();
        let db = scratch.open_db();
        let original_workspace = scratch.register_workspace(&db, "original");
        scratch.register_workspace(&db, "other");
        save_access(&db, desktop_scope(&["original"])).unwrap();
        let (id, token) = {
            let conn = connection(&db).unwrap();
            http_access::set(&conn, true, 23942).unwrap();
            let (client, token) = http_access::issue(&conn, "Retrying Bot", None).unwrap();
            let id = serde_json::to_value(client).unwrap()["id"].as_str().unwrap().to_owned();
            (id, token)
        };
        let (original, permit) = prepare_new_task(&db, &token);
        assert!(finish(&db, &permit.run_id, false, "done").unwrap());
        if legacy_request {
            let conn = connection(&db).unwrap();
            conn.execute(
                "INSERT INTO local_task_requests SELECT ?1,request_id,fingerprint,task_id FROM local_task_client_requests",
                [&original_workspace],
            ).unwrap();
            conn.execute("DELETE FROM local_task_client_requests", []).unwrap();
        }
        let (_, rotated) = http_access::issue(&connection(&db).unwrap(), "Retrying Bot", Some(&id)).unwrap();
        let retry = |token| bot_prepare(&db, token, CODEX_TARGET, REQUEST_ID, TITLE, PROMPT, unexpected_provider_selection);
        save_access(&db, desktop_scope(&["original", "other"])).unwrap();
        assert_eq!(retry(&token).err().as_deref(), Some("TASK_UNAUTHORIZED"));
        let (replayed, permit) = retry(&rotated).unwrap();
        assert_eq!(replayed.id, original.id);
        assert_eq!(replayed.workspace, original_workspace);
        assert!(permit.is_none());

        save_access(&db, desktop_scope(&["other"])).unwrap();
        assert_eq!(retry(&rotated).err().as_deref(), Some("TASK_WORKSPACE_NOT_ALLOWED"));
        assert_eq!(list(&db).unwrap().len(), 1);
    }
}

#[cfg(windows)]
#[test]
fn independent_http_clients_can_reuse_a_request_id_in_the_same_workspace() {
    let scratch = Scratch::new();
    let db = scratch.open_db();
    scratch.register_workspace(&db, "shared");
    save_access(&db, desktop_scope(&["shared"])).unwrap();
    let (first_key, second_key) = {
        let conn = connection(&db).unwrap();
        http_access::set(&conn, true, 23942).unwrap();
        (http_access::issue(&conn, "First Bot", None).unwrap().1,
         http_access::issue(&conn, "Second Bot", None).unwrap().1)
    };
    let (first, run) = prepare_new_task(&db, &first_key);
    assert!(finish(&db, &run.run_id, false, "done").unwrap());
    let (second, _) = prepare_new_task(&db, &second_key);
    assert_ne!(first.id, second.id);
    assert_eq!(first.workspace, second.workspace);
    for (token, task) in [(&first_key, &first), (&second_key, &second)] {
        let (replay, permit) = bot_prepare(&db, token, CODEX_TARGET, REQUEST_ID, TITLE, PROMPT, unexpected_provider_selection).unwrap();
        assert_eq!(replay.id, task.id);
        assert!(permit.is_none());
    }
    assert_eq!(bot_get(&db, &second_key, &first.id).unwrap().id, first.id);
}

#[test]
fn desktop_can_stop_an_unbound_bot_run_without_stopping_its_successor() {
    let scratch = Scratch::new();
    let db = scratch.open_db();
    let (_, token) = scratch.register_and_grant(&db, "workspace", false);
    let (queued, permit) = prepare_new_task(&db, &token);
    let (stopped, process) = interrupt_pending(&db, &queued.id, &permit.run_id).unwrap();
    assert!(process.is_none());
    assert_eq!(stopped.status, "interrupted");
    assert_eq!(claim(&db, &permit, None, &permit.run_id).unwrap_err(), "STALE_TASK_RUN");

    let (task, permit) = bot_prepare(&db, &token, CODEX_TARGET, "running", TITLE, PROMPT, select_local_provider).unwrap();
    let permit = permit.unwrap();
    claim(&db, &permit, None, &permit.run_id).unwrap();
    assert!(get(&db, &task.id).unwrap().session_id.is_none());
    let (stopped, process) = interrupt_pending(&db, &task.id, &permit.run_id).unwrap();
    assert_eq!(stopped.status, "stopping");
    assert_eq!(process.as_deref(), Some(permit.run_id.as_str()));
    assert!(bind(&db, &permit.run_id, SESSION_ID).unwrap());
    assert!(finish(&db, &permit.run_id, false, "").unwrap());
    let (next, _) = bot_prepare(
        &db, &token, Target::Continue { task_id: &task.id, revision: task.revision },
        "continue", "", PROMPT, unexpected_provider_selection,
    ).unwrap();
    assert_eq!(interrupt_pending(&db, &task.id, &permit.run_id).unwrap_err(), "STALE_TASK_RUN");
    let active = get(&db, &task.id).unwrap();
    assert_eq!(active.run_id, next.run_id);
    assert_eq!(active.status, "starting");
}

#[cfg(windows)]
#[test]
fn host_recovers_before_transport_setup_and_cannot_recover_over_another_owner() {
    let scratch = Scratch::new();
    let db = scratch.open_db();
    let (_, token) = scratch.register_and_grant(&db, "workspace", false);
    let (stale, _) = prepare_new_task(&db, &token);
    let lock_path = scratch.0.join("local-tasks.lock");
    let owner = super::super::recover_task_host(&db, &lock_path).unwrap();
    assert_eq!(get(&db, &stale.id).unwrap().status, "interrupted");
    let (live, _) = bot_prepare(&db, &token, CODEX_TARGET, "live", TITLE, PROMPT, select_local_provider).unwrap();
    assert_eq!(super::super::recover_task_host(&db, &lock_path).unwrap_err(), "TASK_HOST_IN_USE");
    assert_eq!(get(&db, &live.id).unwrap().status, "starting");
    drop(owner);
    let _next_owner = super::super::recover_task_host(&db, &lock_path).unwrap();
    assert_eq!(get(&db, &live.id).unwrap().status, "interrupted");
}

#[test]
fn bot_prompt_limit_counts_unicode_characters() {
    let scratch = Scratch::new();
    let db = scratch.open_db();
    let (_, token) = scratch.register_and_grant(&db, "workspace", false);
    let prompt = "中🧪".repeat(16_384);
    assert!(bot_prepare(&db, &token, CODEX_TARGET, "limit", TITLE, &prompt, select_local_provider).unwrap().1.is_some());
    let too_long = prompt + "字";
    assert_eq!(bot_prepare(&db, &token, CODEX_TARGET, "over", TITLE, &too_long, select_local_provider).err().as_deref(), Some("INVALID_TASK_REQUEST"));
}

#[test]
fn selecting_another_channel_uses_its_model_choices() {
    let scratch = Scratch::new();
    let db = scratch.open_db();
    scratch.register_workspace(&db, "workspace");
    let scope = |models| Policy {
        all_workspaces: true,
        workspace_ids: vec![],
        engines: BTreeMap::from([("codex".into(), BTreeMap::from([
            (TEST_CHANNEL.into(), models),
        ]))]),
    };
    for models in [vec![], vec![TEST_MODEL.into(), "desktop-default".into()]] {
        let expected = models.first().cloned();
        let bound = StoredPolicy::bind(&connection(&db).unwrap(), scope(models)).unwrap();
        let selected = bound.select("codex", None, None, Selection {
            provider_id: "other-channel".into(),
            model: Some("desktop-default".into()),
        }).unwrap();
        assert_eq!(selected.provider_id, TEST_CHANNEL);
        assert_eq!(selected.model, expected);
    }
}

#[cfg(windows)]
#[test]
fn http_client_rotation_does_not_change_other_clients_or_stdio_access() {
    let scratch = Scratch::new();
    let db = scratch.open_db();
    scratch.register_workspace(&db, "first");
    save_access(&db, desktop_scope(&["first"])).unwrap();
    let stdio = rotate_access(&db).unwrap();
    let ((first, old_token), (_, second_token)) = {
        let conn = connection(&db).unwrap();
        assert!(!http_access::settings(&conn).unwrap().0);
        let first = http_access::issue(&conn, "First Bot", None).unwrap();
        let second = http_access::issue(&conn, "Second Bot", None).unwrap();
        (first, second)
    };
    assert_eq!(authenticate_http(&db, &old_token).unwrap_err(), "TASK_UNAUTHORIZED");
    http_access::set(&connection(&db).unwrap(), true, 23942).unwrap();
    authenticate_http(&db, &old_token).unwrap();
    assert_eq!(authenticate_http(&db, &stdio).unwrap_err(), "TASK_UNAUTHORIZED");
    assert_eq!(authenticate_stdio(&db, &old_token).unwrap_err(), "TASK_UNAUTHORIZED");
    authenticate_stdio(&db, &stdio).unwrap();
    let (task, permit) = prepare_new_task(&db, &old_token);
    let first = serde_json::to_value(first).unwrap();
    let id = first["id"].as_str().unwrap();
    let (_, new_token) = http_access::issue(&connection(&db).unwrap(), "First Bot", Some(id)).unwrap();
    assert_eq!(authenticate_http(&db, &old_token).unwrap_err(), "TASK_UNAUTHORIZED");
    assert_eq!(claim(&db, &permit, None, &permit.run_id).unwrap_err(), "TASK_AUTHORIZATION_CHANGED");
    authenticate_http(&db, &new_token).unwrap();
    authenticate_http(&db, &second_token).unwrap();
    assert_eq!(bot_get(&db, &stdio, &task.id).unwrap().id, task.id);

    http_access::revoke(&connection(&db).unwrap(), id).unwrap();
    assert_eq!(authenticate_http(&db, &new_token).unwrap_err(), "TASK_UNAUTHORIZED");
    authenticate_http(&db, &second_token).unwrap();
    http_access::set(&connection(&db).unwrap(), false, 23942).unwrap();
    assert_eq!(authenticate_http(&db, &second_token).unwrap_err(), "TASK_UNAUTHORIZED");
    assert_eq!(bot_get(&db, &stdio, &task.id).unwrap().id, task.id);
    let new_stdio = rotate_access(&db).unwrap();
    assert_eq!(authenticate_stdio(&db, &stdio).unwrap_err(), "TASK_UNAUTHORIZED");
    authenticate_stdio(&db, &new_stdio).unwrap();
}

#[cfg(windows)]
#[test]
fn http_scope_does_not_block_handoff_to_a_legacy_stdio_grant() {
    let scratch = Scratch::new();
    let db = scratch.open_db();
    let (_, legacy) = scratch.register_and_grant(&db, "legacy", true);
    scratch.register_workspace(&db, "desktop");
    save_access(&db, desktop_scope(&["desktop"])).unwrap();
    {
        let conn = connection(&db).unwrap();
        http_access::issue(&conn, "HTTP Bot", None).unwrap();
        http_access::set(&conn, true, 23942).unwrap();
    }
    let (task, permit) = prepare_new_task(&db, &legacy);
    claim(&db, &permit, None, &permit.run_id).unwrap();
    bind(&db, &permit.run_id, SESSION_ID).unwrap();
    finish(&db, &permit.run_id, false, "Ready").unwrap();
    let current = get(&db, &task.id).unwrap();
    let human = control(&db, &task.id, current.revision, Controller::Human).unwrap();
    let bot = control(&db, &task.id, human.revision, Controller::Bot).unwrap();
    assert_eq!(bot.controller, Controller::Bot);
    assert_eq!(bot_get(&db, &legacy, &task.id).unwrap().id, task.id);
}
