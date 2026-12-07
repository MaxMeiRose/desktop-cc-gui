use super::*;

#[derive(Default)]
struct Capture(Mutex<Vec<Value>>);

impl Emit for Capture {
    fn emit_json(&self, name: &str, payload: &str) {
        if name == ENGINE_EVENT_NAME {
            self.0
                .lock()
                .unwrap()
                .extend(serde_json::from_str::<Vec<Value>>(payload).unwrap());
        }
    }
}

#[test]
fn bot_output_is_tied_to_its_native_session_and_finishes_the_task() {
    let db = Arc::new(Db::open_at(std::path::Path::new(":memory:")).unwrap());
    let workspace = std::env::temp_dir().to_string_lossy().into_owned();
    db.0.lock()
        .execute(
            "INSERT INTO workspaces(id,path,name) VALUES('test',?1,'test')",
            [&workspace],
        )
        .unwrap();
    let token = state::grant(&db, &workspace, false).unwrap();
    let (task, permit) = state::bot_prepare(
        &db,
        &token,
        state::Target::Create {
            engine: "codex",
            model: None,
            workspace: None,
            channel: None,
        },
        "create-1",
        "",
        "Read the code",
        |_, model| {
            Ok(state::Selection {
                provider_id: crate::config::LOCAL_PROVIDER_ID.into(),
                model: model.map(str::to_owned),
            })
        },
    )
    .unwrap();
    let permit = permit.unwrap();
    state::claim(&db, &permit, None, &permit.run_id).unwrap();
    let output = Arc::new(Capture::default());
    let emitter = TaskEmitter {
        db: db.clone(),
        target: output.clone(),
        run_id: permit.run_id.clone(),
        task_id: task.id.clone(),
        workspace,
        engine: "codex".into(),
        bot: true,
        view: Mutex::new(ObservedTurn {
            prompt: Some("Read the code".into()),
            ..Default::default()
        }),
    };
    let event = |kind, session_id: Value, data| {
        json!({
            "kind":kind, "runId":permit.run_id, "engine":"codex", "sessionId":session_id, "data":data,
        })
    };
    emitter.emit_json(
        ENGINE_EVENT_NAME,
        &json!([
            event("launch", Value::Null, Value::Null),
            event("session", json!("native-thread"), json!("native-thread")),
            event("delta", json!("native-thread"), json!("结果 🐎")),
            event("done", json!("native-thread"), Value::Null),
        ])
        .to_string(),
    );
    let events = output.0.lock().unwrap();
    assert_eq!(
        events
            .iter()
            .map(|event| event["kind"].as_str().unwrap())
            .collect::<Vec<_>>(),
        ["local_task_prompt", "delta", "done"]
    );
    assert!(events
        .iter()
        .all(|event| event["sessionId"] == "native-thread" && event["localTaskId"] == task.id));
    let snapshot = state::bot_get(&db, &token, &task.id).unwrap();
    assert_eq!(snapshot.result.as_deref(), Some("结果 🐎"));
    assert_eq!(snapshot.status, "ready");
    assert!(snapshot.run_id.is_none());
}
