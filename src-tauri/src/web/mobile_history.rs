use crate::history::reader::SessionPage;
use crate::history::Message;
use serde::Serialize;
use sha2::{Digest, Sha256};
use std::io::{self, Write};

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct MobileHistoryPage<Row> {
    messages: Vec<Row>,
    next_before: Option<i64>,
    byte_limit_applied: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    history_revision: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    history_unchanged: Option<bool>,
}

#[derive(Serialize)]
pub(super) struct TextMessage {
    seq: i64,
    role: String,
    text: String,
}

#[derive(Default)]
struct ByteCount(usize);

impl Write for ByteCount {
    fn write(&mut self, bytes: &[u8]) -> io::Result<usize> {
        self.0 = self.0.saturating_add(bytes.len());
        Ok(bytes.len())
    }

    fn flush(&mut self) -> io::Result<()> {
        Ok(())
    }
}

pub(super) fn text_page(
    page: SessionPage,
    budget: usize,
) -> Result<MobileHistoryPage<TextMessage>, String> {
    let rows = page.messages.into_iter().map(|message| TextMessage {
        seq: message.seq,
        role: message.role,
        text: message.text,
    });
    select_text_rows(rows, page.next_before, budget.clamp(32 * 1024, 256 * 1024))
}

pub(super) fn activity_page(
    page: SessionPage,
    budget: usize,
    known_revision: Option<&str>,
) -> Result<MobileHistoryPage<Message>, String> {
    let mut page = select_rows(
        page.messages.into_iter().filter_map(|mut message| {
            if !matches!(
                message.role.as_str(),
                "user" | "assistant" | "thinking" | "tool" | "tool_result"
            ) {
                return None;
            }
            message.images.clear();
            Some(message)
        }),
        |message| message.seq,
        page.next_before,
        budget.clamp(32 * 1024, 256 * 1024),
    )?;
    if let Some(known_revision) = known_revision {
        let mut digest = Sha256::new();
        serde_json::to_writer(&mut digest, &page).map_err(|error| error.to_string())?;
        let revision = format!("{:x}", digest.finalize());
        if revision == known_revision {
            page.messages.clear();
            page.history_unchanged = Some(true);
        }
        page.history_revision = Some(revision);
    }
    Ok(page)
}

fn select_text_rows(
    rows: impl DoubleEndedIterator<Item = TextMessage>,
    next_before: Option<i64>,
    budget: usize,
) -> Result<MobileHistoryPage<TextMessage>, String> {
    select_rows(
        rows.filter(|row| {
            matches!(row.role.as_str(), "user" | "assistant") && !row.text.is_empty()
        }),
        |message| message.seq,
        next_before,
        budget,
    )
}

fn select_rows<Row: Serialize>(
    rows: impl DoubleEndedIterator<Item = Row>,
    seq: impl Fn(&Row) -> i64,
    mut next_before: Option<i64>,
    budget: usize,
) -> Result<MobileHistoryPage<Row>, String> {
    let mut messages = Vec::new();
    let mut used: usize = 2;
    for row in rows.rev() {
        let mut serialized = ByteCount::default();
        serde_json::to_writer(&mut serialized, &row).map_err(|error| error.to_string())?;
        let bytes = serialized.0 + usize::from(!messages.is_empty());
        if !messages.is_empty() && used.saturating_add(bytes) > budget {
            next_before = messages.last().map(&seq);
            break;
        }
        used = used.saturating_add(bytes);
        messages.push(row);
    }
    messages.reverse();
    Ok(MobileHistoryPage {
        messages,
        next_before,
        byte_limit_applied: true,
        history_revision: None,
        history_unchanged: None,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn row(seq: i64, role: &str, text: &str) -> TextMessage {
        TextMessage {
            seq,
            role: role.to_owned(),
            text: text.to_owned(),
        }
    }

    #[test]
    fn uses_serialized_bytes_and_returns_a_cursor_before_the_oldest_retained_row() {
        let text = "中文🙂\n\"\\".repeat(20);
        let first = row(20, "user", &text);
        let second = row(21, "assistant", "newest");
        let exact_budget = serde_json::to_vec(&[&first, &second]).unwrap().len();
        let page =
            select_text_rows([first, second].into_iter(), Some(10), exact_budget - 1).unwrap();
        assert_eq!(page.messages[0].seq, 21);
        assert_eq!(page.messages.len(), 1);
        assert_eq!(page.next_before, Some(21));
        assert!(page.byte_limit_applied);
    }

    #[test]
    fn preserves_a_single_large_message_and_makes_paging_progress() {
        let text = "answer🙂".repeat(30);
        let page = select_text_rows(
            [row(1, "user", "first"), row(2, "assistant", &text)].into_iter(),
            None,
            40,
        )
        .unwrap();
        assert_eq!(page.next_before, Some(2));
        assert_eq!(page.messages[0].text, text);
    }

    #[test]
    fn omits_nontext_rows_and_keeps_the_reader_cursor() {
        let page = select_text_rows(
            [row(4, "tool", "output"), row(5, "thinking", "internal")].into_iter(),
            Some(4),
            32 * 1024,
        )
        .unwrap();
        assert!(page.messages.is_empty());
        assert_eq!(page.next_before, Some(4));
    }

    #[test]
    fn keeps_chronological_order_on_an_exact_boundary() {
        let rows = [row(2, "user", "hello"), row(4, "assistant", "world")];
        let limit = serde_json::to_vec(&rows).unwrap().len();
        let page = select_text_rows(rows.into_iter(), Some(1), limit).unwrap();
        assert_eq!(
            page.messages.iter().map(|row| row.seq).collect::<Vec<_>>(),
            [2, 4]
        );
        assert_eq!(page.next_before, Some(1));
    }

    #[test]
    fn activity_page_keeps_tool_payload_and_thinking_under_the_byte_budget() {
        let message = |seq, role: &str, text: String| Message {
            seq,
            role: role.to_owned(),
            text,
            ts: None,
            path: None,
            args: None,
            result: None,
            todos: None,
            usage: None,
            model: None,
            effort: None,
            duration_ms: None,
            images: Vec::new(),
        };
        let older = message(1, "user", "x".repeat(32 * 1024));
        let thinking = message(2, "thinking", "检查🙂".to_owned());
        let mut tool = message(3, "tool", "Read".to_owned());
        tool.args = Some(serde_json::json!({"path": "README.md"}));
        tool.result = Some(serde_json::json!({"text": "原始结果"}));
        let page = activity_page(
            SessionPage {
                messages: vec![older, thinking, tool],
                next_before: None,
                subagent_history: Vec::new(),
                latest_usage: None,
            },
            32 * 1024,
            None,
        )
        .unwrap();
        assert_eq!(page.next_before, Some(2));
        assert_eq!(page.messages[0].text, "检查🙂");
        assert_eq!(
            page.messages[1].args,
            Some(serde_json::json!({"path": "README.md"}))
        );
        assert_eq!(
            page.messages[1].result,
            Some(serde_json::json!({"text": "原始结果"}))
        );
    }

    #[test]
    fn matching_latest_revision_omits_rows_but_changes_return_the_page() {
        let page = |text: &str, next_before| SessionPage {
            messages: vec![Message {
                seq: 5,
                role: "assistant".into(),
                text: text.into(),
                ts: None,
                path: None,
                args: None,
                result: None,
                todos: None,
                usage: None,
                model: None,
                effort: None,
                duration_ms: None,
                images: Vec::new(),
            }],
            next_before,
            subagent_history: Vec::new(),
            latest_usage: None,
        };
        let original = activity_page(page("中文🙂", Some(5)), 256 * 1024, Some("")).unwrap();
        let revision = original.history_revision.as_deref().unwrap();
        assert_eq!(revision.len(), 64);
        assert_eq!(original.messages[0].text, "中文🙂");

        let unchanged = activity_page(page("中文🙂", Some(5)), 256 * 1024, Some(revision)).unwrap();
        assert!(unchanged.messages.is_empty());
        assert_eq!(unchanged.history_revision.as_deref(), Some(revision));
        assert_eq!(unchanged.history_unchanged, Some(true));

        for changed in [page("新内容🙂", Some(5)), page("中文🙂", None)] {
            let updated = activity_page(changed, 256 * 1024, Some(revision)).unwrap();
            assert_ne!(updated.history_revision.as_deref(), Some(revision));
            assert_eq!(updated.history_unchanged, None);
            assert_eq!(updated.messages.len(), 1);
        }

        let legacy = activity_page(page("中文🙂", Some(5)), 256 * 1024, None).unwrap();
        let json = serde_json::to_value(legacy).unwrap();
        assert!(json.get("historyRevision").is_none());
        assert!(json.get("historyUnchanged").is_none());
        assert_eq!(json["messages"].as_array().unwrap().len(), 1);
    }
}
