use crate::api_client::{
    authed_json, authed_json_with_token, ensure_session_token, format_http_error,
    handle_unauthorized, PHONE_API_BASE,
};
use crate::models::{
    ApiErrorResponse, ChatRequest, ChatSettings, ChatStreamDoneDto, ChatStreamStartDto,
    ChatStreamTokenDto, ChatStreamUiEvent, ResetConversationRequest, ResetConversationResponse,
    StartChatStreamAck, StopChatResponse,
};
use crate::sse::{SseFrame, Utf8SseStreamDecoder};
use crate::state::SharedState;
use reqwest::{Method, StatusCode};
use std::sync::Arc;
use tauri::{AppHandle, Emitter};
use tokio::sync::watch;

pub const EVENT_CHAT_STREAM: &str = "chat-stream-event";

async fn wait_for_session_end(session: &mut watch::Receiver<Option<String>>, token: &str) {
    while session.borrow_and_update().as_deref() == Some(token) {
        if session.changed().await.is_err() {
            break;
        }
    }
}

pub async fn start_chat_stream_internal(
    state: &Arc<SharedState>,
    app: &AppHandle,
    stream_id: Option<String>,
    request: ChatRequest,
) -> Result<StartChatStreamAck, String> {
    let token = ensure_session_token(state, app).await?;
    let mut session_rx = state.subscribe_session();
    let stream_id = stream_id
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty())
        .unwrap_or_else(|| SharedState::generate_random_hex(12));

    let url = format!("{PHONE_API_BASE}/api/chat");
    let start_request = state
        .inference_client
        .post(&url)
        .bearer_auth(&token)
        .json(&request)
        .send();
    let response = tokio::select! {
        biased;
        _ = wait_for_session_end(&mut session_rx, &token) => {
            return Err("USB pairing session ended before generation started.".to_string());
        }
        result = start_request => result.map_err(|e| {
            state.notify_health_probe();
            format!("Failed to reach phone API at {PHONE_API_BASE}/api/chat: {e}")
        })?,
    };

    let status_code = response.status();
    if status_code == StatusCode::UNAUTHORIZED {
        return Err(handle_unauthorized(state, app, &token).await);
    }
    if !status_code.is_success() {
        let body = response.text().await.unwrap_or_default();
        return Err(format_http_error(status_code, &body));
    }

    let state_clone = Arc::clone(state);
    let app_clone = app.clone();
    let stream_id_clone = stream_id.clone();

    tauri::async_runtime::spawn(async move {
        consume_chat_sse_stream(
            state_clone, app_clone, stream_id_clone, request, response, session_rx, token,
        ).await;
    });

    Ok(StartChatStreamAck { stream_id })
}

pub async fn stop_chat_internal(
    state: &Arc<SharedState>,
    app: &AppHandle,
) -> Result<StopChatResponse, String> {
    let token = ensure_session_token(state, app).await?;
    let res = authed_json_with_token::<StopChatResponse, ()>(
        &state.http_client, state, app, &token, Method::POST, "/api/chat/stop", None, false,
    ).await;
    // A delayed stop response belongs to the session that sent it.
    if state.inner.lock().await.session_token.as_deref() == Some(token.as_str()) {
        state.notify_chat_stop();
    }
    res
}

pub async fn reset_chat_internal(
    state: &Arc<SharedState>,
    app: &AppHandle,
    request: ResetConversationRequest,
) -> Result<ResetConversationResponse, String> {
    authed_json(
        state,
        app,
        Method::POST,
        "/api/chat/reset",
        Some(&request),
        false,
    )
    .await
}

async fn consume_chat_sse_stream(
    state: Arc<SharedState>,
    app: AppHandle,
    stream_id: String,
    request: ChatRequest,
    mut response: reqwest::Response,
    mut session_rx: watch::Receiver<Option<String>>,
    token: String,
) {
    let mut shutdown_rx = state.subscribe_shutdown();
    let mut chat_stop_rx = state.subscribe_chat_stop();
    let mut decoder = Utf8SseStreamDecoder::default();
    let mut terminal_emitted = false;
    let mut partial_text = String::new();
    let mut partial_thinking = String::new();
    let mut active_chat_id = request.chat_id.clone().unwrap_or_default();
    let mut active_model_id = String::new();
    let mut active_task_id = request.task_id.clone().unwrap_or_else(|| "llm_chat".to_string());
    let mut active_settings = ChatSettings {
        temperature: request.temperature.unwrap_or(0.8),
        top_k: request.top_k.unwrap_or(40),
        top_p: request.top_p.unwrap_or(0.95),
        max_tokens: request.max_tokens.unwrap_or(1024),
    };

    loop {
        enum ChunkOrControl {
            Chunk(Result<Option<Vec<u8>>, String>),
            Interrupted(String, String),
            StoppedByUser,
        }

        let next = tokio::select! {
            biased;
            changed = shutdown_rx.changed() => {
                if changed.is_err() || *shutdown_rx.borrow() {
                    ChunkOrControl::Interrupted("shutdown".to_string(), "Desktop application shutting down.".to_string())
                } else {
                    continue;
                }
            }
            _ = wait_for_session_end(&mut session_rx, &token) => {
                ChunkOrControl::Interrupted("usb_disconnected".to_string(), "USB pairing session ended before generation finished.".to_string())
            }
            changed = chat_stop_rx.changed() => {
                if changed.is_ok() {
                    // Wait briefly for the phone's SSE `done` frame before forcefully closing the stream.
                    let deadline = tokio::time::Instant::now() + std::time::Duration::from_millis(350);
                    let mut final_chunk = None;
                    while tokio::time::Instant::now() < deadline {
                        let rem = deadline.saturating_duration_since(tokio::time::Instant::now());
                        match tokio::time::timeout(rem, response.chunk()).await {
                            Ok(Ok(Some(b))) => {
                                let bytes = b.to_vec();
                                for frame in decoder.push_bytes(&bytes) {
                                    if let Some(ev) = decode_chat_sse_frame(&stream_id, frame) {
                                        if let ChatStreamUiEvent::Done { ref info, .. } = ev {
                                            let cid = if info.chat_id.is_empty() { active_chat_id.clone() } else { info.chat_id.clone() };
                                            state.chat_history.record_local_turn(
                                                &cid,
                                                &active_model_id,
                                                &active_task_id,
                                                request.system_instruction.as_deref().unwrap_or(""),
                                                active_settings.clone(),
                                                &request.prompt,
                                                &info.final_response,
                                                info.thinking.clone(),
                                                info.cancelled,
                                            );
                                            terminal_emitted = true;
                                        }
                                        let _ = app.emit(EVENT_CHAT_STREAM, ev);
                                    }
                                }
                                if terminal_emitted {
                                    break;
                                }
                            }
                            Ok(Ok(None)) | Ok(Err(_)) | Err(_) => {
                                final_chunk = Some(());
                                break;
                            }
                        }
                    }
                    let _ = final_chunk;
                    ChunkOrControl::StoppedByUser
                } else {
                    continue;
                }
            }
            chunk = response.chunk() => {
                let mapped = chunk
                    .map(|opt| opt.map(|b| b.to_vec()))
                    .map_err(|e| e.to_string());
                ChunkOrControl::Chunk(mapped)
            }
        };

        match next {
            ChunkOrControl::StoppedByUser => {
                if !terminal_emitted {
                    let cid = active_chat_id.clone();
                    let thinking_opt = if partial_thinking.is_empty() {
                        None
                    } else {
                        Some(partial_thinking.clone())
                    };
                    state.chat_history.record_local_turn(
                        &cid,
                        &active_model_id,
                        &active_task_id,
                        request.system_instruction.as_deref().unwrap_or(""),
                        active_settings.clone(),
                        &request.prompt,
                        &partial_text,
                        thinking_opt.clone(),
                        true,
                    );
                    let _ = app.emit(
                        EVENT_CHAT_STREAM,
                        ChatStreamUiEvent::Done {
                            stream_id: stream_id.clone(),
                            info: ChatStreamDoneDto {
                                chat_id: cid,
                                final_response: partial_text,
                                thinking: thinking_opt,
                                duration_ms: 0,
                                ttft_ms: None,
                                chunk_count: 0,
                                cancelled: true,
                                avail_mem_mb: 0,
                                thermal_status: String::new(),
                            },
                        },
                    );
                }
                break;
            }
            ChunkOrControl::Interrupted(code, msg) => {
                if !terminal_emitted {
                    let _ = app.emit(
                        EVENT_CHAT_STREAM,
                        ChatStreamUiEvent::Error {
                            stream_id: stream_id.clone(),
                            error: code,
                            message: msg,
                        },
                    );
                }
                break;
            }
            ChunkOrControl::Chunk(Ok(Some(bytes))) => {
                for frame in decoder.push_bytes(&bytes) {
                    if let Some(ev) = decode_chat_sse_frame(&stream_id, frame) {
                        match &ev {
                            ChatStreamUiEvent::Start { info, .. } => {
                                if !info.chat_id.is_empty() {
                                    active_chat_id = info.chat_id.clone();
                                }
                                active_model_id = info.model_name.clone();
                                active_task_id = info.task_id.clone();
                                active_settings = ChatSettings {
                                    temperature: info.temperature,
                                    top_k: info.top_k,
                                    top_p: info.top_p,
                                    max_tokens: info.max_tokens,
                                };
                                state.chat_history.upsert_chat_start(
                                    &active_chat_id,
                                    &active_model_id,
                                    &active_task_id,
                                    request.system_instruction.as_deref().unwrap_or(""),
                                    active_settings.clone(),
                                    &request.prompt,
                                );
                            }
                            ChatStreamUiEvent::Done { info, .. } => {
                                let cid = if info.chat_id.is_empty() {
                                    active_chat_id.clone()
                                } else {
                                    info.chat_id.clone()
                                };
                                state.chat_history.record_local_turn(
                                    &cid,
                                    &active_model_id,
                                    &active_task_id,
                                    request.system_instruction.as_deref().unwrap_or(""),
                                    active_settings.clone(),
                                    &request.prompt,
                                    &info.final_response,
                                    info.thinking.clone(),
                                    info.cancelled,
                                );
                                terminal_emitted = true;
                            }
                            ChatStreamUiEvent::Error { .. } => {
                                terminal_emitted = true;
                            }
                            ChatStreamUiEvent::Token { token, thinking, .. } => {
                                partial_text.push_str(token);
                                if let Some(t) = thinking {
                                    partial_thinking.push_str(t);
                                }
                            }
                        }
                        let _ = app.emit(EVENT_CHAT_STREAM, ev);
                    }
                }
                if terminal_emitted {
                    break;
                }
            }
            ChunkOrControl::Chunk(Ok(None)) => {
                if !terminal_emitted {
                    state.notify_health_probe();
                    let _ = app.emit(
                        EVENT_CHAT_STREAM,
                        ChatStreamUiEvent::Error {
                            stream_id: stream_id.clone(),
                            error: "stream_ended".to_string(),
                            message: "Phone stream closed unexpectedly before completion.".to_string(),
                        },
                    );
                }
                break;
            }
            ChunkOrControl::Chunk(Err(err)) => {
                if !terminal_emitted {
                    state.notify_health_probe();
                    let _ = app.emit(
                        EVENT_CHAT_STREAM,
                        ChatStreamUiEvent::Error {
                            stream_id: stream_id.clone(),
                            error: "stream_error".to_string(),
                            message: format!("USB chat stream interrupted: {err}"),
                        },
                    );
                }
                break;
            }
        }
    }
}

pub fn decode_chat_sse_frame(stream_id: &str, frame: SseFrame) -> Option<ChatStreamUiEvent> {
    match frame.event.as_str() {
        "start" => serde_json::from_str::<ChatStreamStartDto>(&frame.data)
            .ok()
            .map(|info| ChatStreamUiEvent::Start {
                stream_id: stream_id.to_string(),
                info,
            }),
        "token" => serde_json::from_str::<ChatStreamTokenDto>(&frame.data)
            .ok()
            .map(|dto| ChatStreamUiEvent::Token {
                stream_id: stream_id.to_string(),
                token: dto.token,
                thinking: dto.thinking,
            }),
        "done" => serde_json::from_str::<ChatStreamDoneDto>(&frame.data)
            .ok()
            .map(|info| ChatStreamUiEvent::Done {
                stream_id: stream_id.to_string(),
                info,
            }),
        "error" => serde_json::from_str::<ApiErrorResponse>(&frame.data)
            .ok()
            .map(|err| ChatStreamUiEvent::Error {
                stream_id: stream_id.to_string(),
                error: err.error,
                message: err.message,
            }),
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn rapid_repair_ends_old_stream_even_if_disconnect_was_not_observed() {
        let (sender, mut old_stream) = watch::channel(Some("old-token".to_string()));
        sender.send_replace(None);
        sender.send_replace(Some("new-token".to_string()));
        let mut late_stream = sender.subscribe();

        for session in [&mut old_stream, &mut late_stream] {
            tokio::time::timeout(
                std::time::Duration::from_secs(1),
                wait_for_session_end(session, "old-token"),
            )
            .await
            .expect("the old stream should end when its token is replaced");
        }
    }

    #[test]
    fn decodes_chat_sse_events_and_split_utf8() {
        let mut decoder = Utf8SseStreamDecoder::default();
        // Split a 4-byte emoji across chunks inside an SSE token frame
        let full = "event: token\ndata: {\"token\":\"Hi 🚀\",\"thinking\":null}\n\n".as_bytes();
        let split_idx = 30;
        let mut events = Vec::new();
        for frame in decoder.push_bytes(&full[..split_idx]) {
            if let Some(ev) = decode_chat_sse_frame("s1", frame) {
                events.push(ev);
            }
        }
        assert!(events.is_empty());
        for frame in decoder.push_bytes(&full[split_idx..]) {
            if let Some(ev) = decode_chat_sse_frame("s1", frame) {
                events.push(ev);
            }
        }
        assert_eq!(events.len(), 1);
        match &events[0] {
            ChatStreamUiEvent::Token {
                stream_id,
                token,
                thinking,
            } => {
                assert_eq!(stream_id, "s1");
                assert_eq!(token, "Hi 🚀");
                assert!(thinking.is_none());
            }
            other => panic!("Unexpected event: {other:?}"),
        }

        let done_frame = SseFrame {
            event: "done".to_string(),
            data: r#"{"finalResponse":"Hi 🚀","thinking":null,"durationMs":420,"ttftMs":110,"chunkCount":2,"cancelled":false,"availMemMb":2100,"thermalStatus":"NONE"}"#.to_string(),
        };
        let decoded_done = decode_chat_sse_frame("s1", done_frame).expect("should parse done");
        match decoded_done {
            ChatStreamUiEvent::Done { info, .. } => {
                assert_eq!(info.final_response, "Hi 🚀");
                assert_eq!(info.duration_ms, 420);
                assert_eq!(info.ttft_ms, Some(110));
                assert!(!info.cancelled);
            }
            other => panic!("Expected Done, got {other:?}"),
        }
    }
}
