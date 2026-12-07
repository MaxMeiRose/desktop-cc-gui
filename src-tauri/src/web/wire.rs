use std::io::Write;
use std::sync::Arc;

use axum::body::Bytes;
use axum::extract::ws::{Message, Utf8Bytes};
use flate2::{write::GzEncoder, Compression};
use serde_json::json;
use tokio::sync::OnceCell;

const GZIP_MIN_BYTES: usize = 16 * 1024;
const GZIP_MAX_BYTES: usize = 16 * 1024 * 1024;
const GZIP_HISTORY_RANGE: std::ops::RangeInclusive<usize> = 48 * 1024..=512 * 1024;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(super) enum Wire {
    Legacy,
    Json,
    Gzip,
}

impl Wire {
    pub(super) fn negotiate(protocol: Option<&str>, encoding: Option<&str>) -> Self {
        match (protocol, encoding) {
            (Some("2"), Some("gzip")) => Self::Gzip,
            (Some("2"), _) => Self::Json,
            _ => Self::Legacy,
        }
    }

    pub(super) fn hello(self, app_version: &str) -> Message {
        let mut hello = json!({"type": "hello", "version": app_version});
        if self != Self::Legacy {
            hello["protocol"] = json!(2);
            let encoding = if self == Self::Gzip {
                "gzip"
            } else {
                "identity"
            };
            hello["encoding"] = json!(encoding);
        }
        Message::Text(hello.to_string().into())
    }
}

#[derive(Clone)]
pub(super) struct Frame {
    text: Utf8Bytes,
    gzip: Option<Arc<OnceCell<Option<Bytes>>>>,
    compare_gzip_levels: bool,
}

impl Frame {
    pub(super) fn new(text: String, compressible: bool) -> Self {
        let gzip = (compressible && (GZIP_MIN_BYTES..=GZIP_MAX_BYTES).contains(&text.len()))
            .then(|| Arc::new(OnceCell::new()));
        Self {
            text: text.into(),
            gzip,
            compare_gzip_levels: false,
        }
    }

    pub(super) fn response(text: String, command: &str) -> Self {
        let compressible = compress_response(command);
        let compare_gzip_levels = compressible && GZIP_HISTORY_RANGE.contains(&text.len());
        let mut frame = Self::new(text, compressible);
        frame.compare_gzip_levels = compare_gzip_levels;
        frame
    }

    pub(super) fn resync() -> Self {
        Self::new(
            json!({"type": "resync", "reason": "event_gap"}).to_string(),
            false,
        )
    }

    pub(super) async fn encode(self, wire: Wire) -> Message {
        let Some(cache) = self.gzip.as_ref().filter(|_| wire == Wire::Gzip) else {
            return Message::Text(self.text);
        };
        let encoded = cache
            .get_or_init(|| async {
                let text = self.text.clone();
                let compare_levels = self.compare_gzip_levels;
                tokio::task::spawn_blocking(move || gzip_payload(text.as_bytes(), compare_levels))
                    .await
                    .ok()
                    .flatten()
            })
            .await;
        match encoded {
            Some(bytes) => Message::Binary(bytes.clone()),
            None => Message::Text(self.text),
        }
    }
}

fn compress_response(command: &str) -> bool {
    matches!(
        command,
        "load_session_page" | "load_remote_session_page" | "restore_session"
    )
}

fn gzip_payload(bytes: &[u8], compare_levels: bool) -> Option<Bytes> {
    let fast = gzip(bytes, Compression::fast());
    if !compare_levels {
        return fast;
    }
    let balanced = gzip(bytes, Compression::new(6));
    match (fast, balanced) {
        (Some(fast), Some(balanced)) if balanced.len() < fast.len() => Some(balanced),
        (fast, balanced) => fast.or(balanced),
    }
}

fn gzip(bytes: &[u8], compression: Compression) -> Option<Bytes> {
    let mut encoder = GzEncoder::new(Vec::new(), compression);
    encoder.write_all(bytes).ok()?;
    let compressed = encoder.finish().ok()?;
    (compressed.len() < bytes.len()).then(|| Bytes::from(compressed))
}

#[cfg(test)]
mod tests {
    use super::*;
    use flate2::read::GzDecoder;
    use std::io::Read;

    #[test]
    fn wire_negotiates_without_changing_legacy_hello() {
        for (protocol, encoding, expected) in [
            (None, None, Wire::Legacy),
            (Some("3"), Some("gzip"), Wire::Legacy),
            (Some("2"), Some("unknown"), Wire::Json),
            (Some("2"), Some("gzip"), Wire::Gzip),
        ] {
            assert_eq!(Wire::negotiate(protocol, encoding), expected);
        }
        let Message::Text(hello) = Wire::Legacy.hello("test") else {
            panic!("expected text")
        };
        assert_eq!(
            serde_json::from_str::<serde_json::Value>(&hello).unwrap(),
            json!({"type": "hello", "version": "test"})
        );
        let Message::Text(hello) = Wire::Gzip.hello("test") else {
            panic!("expected text")
        };
        assert_eq!(
            serde_json::from_str::<serde_json::Value>(&hello).unwrap(),
            json!({"type": "hello", "version": "test", "protocol": 2, "encoding": "gzip"})
        );
    }

    #[tokio::test]
    async fn wire_compresses_large_chat_frames_without_changing_json() {
        let text =
            json!({"type": "response", "payload": "中文🙂\n".repeat(GZIP_MIN_BYTES)}).to_string();
        let frame = Frame::new(text.clone(), true);
        let Message::Binary(bytes) = frame.clone().encode(Wire::Gzip).await else {
            panic!("expected gzip")
        };
        assert!(bytes.len() < text.len());
        let mut decoded = String::new();
        GzDecoder::new(bytes.as_ref())
            .read_to_string(&mut decoded)
            .unwrap();
        assert_eq!(decoded, text);
        for wire in [Wire::Legacy, Wire::Json] {
            let Message::Text(raw) = frame.clone().encode(wire).await else {
                panic!("expected text")
            };
            assert_eq!(raw.as_str(), text);
        }
        assert!(matches!(
            Frame::new(text, false).encode(Wire::Gzip).await,
            Message::Text(_)
        ));
        assert!(matches!(
            Frame::resync().encode(Wire::Gzip).await,
            Message::Text(_)
        ));
        assert!(matches!(
            Frame::new("短消息".into(), true).encode(Wire::Gzip).await,
            Message::Text(_)
        ));
        assert!(compress_response("load_session_page"));
        assert!(!compress_response("get_app_settings"));
    }

    #[tokio::test]
    async fn bulk_history_chooses_the_smaller_gzip_without_changing_stream_or_legacy_frames() {
        let text = json!({"messages": (0..640).map(|seq| json!({
            "seq": seq,
            "text": format!("### 记录 {seq} 🙂\n| Name | Value |\n| --- | --- |\n| answer | 增量同步 |"),
        })).collect::<Vec<_>>()}).to_string();
        let bulk = Frame::response(text.clone(), "load_session_page");
        assert!(bulk.compare_gzip_levels);
        let chat = Frame::new(text.clone(), true);
        assert!(!chat.compare_gzip_levels);
        let (Message::Binary(best), Message::Binary(fast)) = (
            bulk.clone().encode(Wire::Gzip).await,
            chat.encode(Wire::Gzip).await,
        ) else {
            panic!("expected gzip frames")
        };
        let balanced = gzip(text.as_bytes(), Compression::new(6)).unwrap();
        assert_eq!(best.len(), fast.len().min(balanced.len()));
        let mut decoded = String::new();
        GzDecoder::new(best.as_ref())
            .read_to_string(&mut decoded)
            .unwrap();
        assert_eq!(decoded, text);
        let Message::Text(identity) = bulk.encode(Wire::Json).await else {
            panic!("expected JSON")
        };
        assert_eq!(identity.as_str(), text);
        let short = Frame::response("{}".into(), "load_remote_session_page");
        assert!(matches!(short.encode(Wire::Gzip).await, Message::Text(_)));
        let huge = Frame::response("x".repeat(512 * 1024 + 1), "restore_session");
        assert!(!huge.compare_gzip_levels);
    }
}
