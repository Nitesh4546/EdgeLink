use crate::api_client::{handle_unauthorized, PHONE_API_BASE};
use crate::models::{DownloadProgressEvent, DownloadSnapshotEvent};
use crate::state::SharedState;
use reqwest::StatusCode;
use std::sync::Arc;
use std::time::Duration;
use tauri::{AppHandle, Emitter};

pub const EVENT_DOWNLOADS_SNAPSHOT: &str = "downloads-snapshot";
pub const EVENT_DOWNLOAD_PROGRESS: &str = "download-progress";

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SseFrame {
    pub event: String,
    pub data: String,
}

/// Incremental Server-Sent Events parser handling arbitrary chunk boundaries.
#[derive(Default)]
pub struct SseFrameParser {
    line_buf: String,
    current_event: Option<String>,
    data_lines: Vec<String>,
}

impl SseFrameParser {
    pub fn push_chunk(&mut self, text: &str) -> Vec<SseFrame> {
        let mut frames = Vec::new();
        self.line_buf.push_str(text);

        while let Some(pos) = self.line_buf.find('\n') {
            let raw_line = self.line_buf[..pos].trim_end_matches('\r').to_string();
            self.line_buf.drain(..=pos);
            if let Some(frame) = self.process_line(&raw_line) {
                frames.push(frame);
            }
        }
        frames
    }

    fn process_line(&mut self, line: &str) -> Option<SseFrame> {
        if line.is_empty() {
            if self.data_lines.is_empty() && self.current_event.is_none() {
                return None;
            }
            let event = self
                .current_event
                .take()
                .unwrap_or_else(|| "message".to_string());
            let data = self.data_lines.join("\n");
            self.data_lines.clear();
            if data.is_empty() {
                return None;
            }
            return Some(SseFrame { event, data });
        }

        if line.starts_with(':') {
            return None;
        }

        if let Some((field, raw_val)) = line.split_once(':') {
            let value = raw_val.strip_prefix(' ').unwrap_or(raw_val);
            match field {
                "event" => self.current_event = Some(value.to_string()),
                "data" => self.data_lines.push(value.to_string()),
                _ => {}
            }
        }
        None
    }
}

/// Combines UTF-8 multi-byte chunk buffering with incremental SSE frame parsing.
#[derive(Default)]
pub struct Utf8SseStreamDecoder {
    parser: SseFrameParser,
    utf8_remainder: Vec<u8>,
}

impl Utf8SseStreamDecoder {
    pub fn push_bytes(&mut self, bytes: &[u8]) -> Vec<SseFrame> {
        self.utf8_remainder.extend_from_slice(bytes);
        let text = match std::str::from_utf8(&self.utf8_remainder) {
            Ok(s) => {
                let owned = s.to_string();
                self.utf8_remainder.clear();
                owned
            }
            Err(err) => {
                let valid_up_to = err.valid_up_to();
                if valid_up_to == 0 {
                    return Vec::new();
                }
                let owned = String::from_utf8_lossy(&self.utf8_remainder[..valid_up_to]).into_owned();
                self.utf8_remainder.drain(..valid_up_to);
                owned
            }
        };
        self.parser.push_chunk(&text)
    }
}

pub fn spawn_download_sse_listener(state: Arc<SharedState>, app: AppHandle) {
    if !state.try_mark_sse_started() {
        return;
    }

    let mut shutdown_rx = state.subscribe_shutdown();
    let mut session_rx = state.subscribe_session();

    tauri::async_runtime::spawn(async move {
        loop {
            let maybe_token = session_rx.borrow().clone();
            let Some(token) = maybe_token else {
                tokio::select! {
                    changed = shutdown_rx.changed() => {
                        if changed.is_err() || *shutdown_rx.borrow() {
                            break;
                        }
                    }
                    changed = session_rx.changed() => {
                        if changed.is_err() {
                            break;
                        }
                    }
                }
                continue;
            };

            let stream_result = tokio::select! {
                changed = shutdown_rx.changed() => {
                    if changed.is_err() || *shutdown_rx.borrow() {
                        break;
                    }
                    StreamExit::SessionChanged
                }
                changed = session_rx.changed() => {
                    if changed.is_err() {
                        break;
                    }
                    StreamExit::SessionChanged
                }
                res = consume_sse_stream(&state, &app, &token) => res,
            };

            match stream_result {
                StreamExit::Unauthorized => {
                    if *shutdown_rx.borrow() {
                        break;
                    }
                }
                StreamExit::SessionChanged => {}
                StreamExit::Disconnected => {
                    state.notify_health_probe();
                    tokio::select! {
                        changed = shutdown_rx.changed() => {
                            if changed.is_err() || *shutdown_rx.borrow() {
                                break;
                            }
                        }
                        changed = session_rx.changed() => {
                            if changed.is_err() {
                                break;
                            }
                        }
                        _ = tokio::time::sleep(Duration::from_secs(2)) => {}
                    }
                }
            }
        }
    });
}

enum StreamExit {
    SessionChanged,
    Unauthorized,
    Disconnected,
}

async fn consume_sse_stream(
    state: &Arc<SharedState>,
    app: &AppHandle,
    token: &str,
) -> StreamExit {
    let url = format!("{PHONE_API_BASE}/api/downloads/events");
    let response = match state.sse_client.get(&url).bearer_auth(token).send().await {
        Ok(resp) => resp,
        Err(_) => return StreamExit::Disconnected,
    };

    let status = response.status();
    if status == StatusCode::UNAUTHORIZED {
        let _ = handle_unauthorized(state, app, token).await;
        return StreamExit::Unauthorized;
    }
    if !status.is_success() {
        return StreamExit::Disconnected;
    }

    let mut decoder = Utf8SseStreamDecoder::default();
    let mut response = response;

    loop {
        match response.chunk().await {
            Ok(Some(bytes)) => {
                for frame in decoder.push_bytes(&bytes) {
                    dispatch_frame(app, frame);
                }
            }
            Ok(None) => return StreamExit::Disconnected,
            Err(_) => return StreamExit::Disconnected,
        }
    }
}

fn dispatch_frame(app: &AppHandle, frame: SseFrame) {
    match frame.event.as_str() {
        "snapshot" => {
            if let Ok(payload) = serde_json::from_str::<DownloadSnapshotEvent>(&frame.data) {
                let _ = app.emit(EVENT_DOWNLOADS_SNAPSHOT, payload);
            }
        }
        "download-progress" => {
            if let Ok(payload) = serde_json::from_str::<DownloadProgressEvent>(&frame.data) {
                let _ = app.emit(EVENT_DOWNLOAD_PROGRESS, payload);
            }
        }
        _ => {}
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_split_sse_frames_and_ignores_comments() {
        let mut parser = SseFrameParser::default();
        assert!(parser.push_chunk(": keep-alive\n\n").is_empty());

        let part1 = "event: download-progress\nda";
        let part2 = "ta: {\"modelName\":\"Gemma3-1B-IT\"}\r\n\r\n";
        assert!(parser.push_chunk(part1).is_empty());
        let frames = parser.push_chunk(part2);
        assert_eq!(
            frames,
            vec![SseFrame {
                event: "download-progress".to_string(),
                data: "{\"modelName\":\"Gemma3-1B-IT\"}".to_string(),
            }]
        );
    }
}
