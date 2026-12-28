use crate::models::{
    ApiErrorResponse, ChatDetailResponse, ChatListResponse, ChatRecord, ChatSummary,
    ClearChatsResponse, ConnectionPhase, CreateChatRequest, DeleteChatResponse,
    DeleteModelResponse, DeviceStatusResponse, DownloadActionResponse, HfTokenStatusResponse,
    LoadModelRequest, LoadModelResponse, ModelDownloadStatusDto, ModelRuntimeResponse,
    ModelsResponse, SetHfTokenRequest, StartDownloadRequest, TasksResponse,
    UnloadModelResponse, UpdateChatRequest,
};
use crate::state::SharedState;
use reqwest::{Method, StatusCode};
use serde::de::DeserializeOwned;
use serde::Serialize;
use std::sync::Arc;
use std::time::Duration;
use tauri::AppHandle;

pub const PHONE_API_BASE: &str = "http://127.0.0.1:8080";

pub async fn handle_unauthorized(state: &Arc<SharedState>, app: &AppHandle) -> String {
    let snapshot = {
        let mut guard = state.inner.lock().await;
        guard.session_token = None;
        guard.last_status = None;
        guard.connected_device = None;
        guard.phase = ConnectionPhase::StaleToken;
        guard.last_error = Some(
            "Session token was rejected (HTTP 401). Waiting for phone to re-pair.".to_string(),
        );
        state.notify_session_token(None);
        state.build_snapshot(&guard)
    };
    state.emit_snapshot(app, &snapshot);
    "Unauthorized (HTTP 401): stale or cleared session token".to_string()
}

pub async fn handle_transport_disconnect(
    state: &Arc<SharedState>,
    app: &AppHandle,
    used_token: &str,
    err_msg: String,
) -> String {
    let maybe_snapshot = {
        let mut guard = state.inner.lock().await;
        if guard.session_token.as_deref() == Some(used_token) {
            guard.session_token = None;
            guard.last_status = None;
            guard.connected_device = None;
            guard.phase = if guard
                .usb_device
                .as_ref()
                .map(|d| d.tunnels_active)
                .unwrap_or(false)
            {
                ConnectionPhase::WaitingForHandshake
            } else {
                ConnectionPhase::WaitingForDevice
            };
            guard.last_error = Some(if err_msg.contains("server stopped") {
                err_msg.clone()
            } else {
                format!(
                    "Phone server unreachable ({err_msg}). Start Desktop Connection on phone."
                )
            });
            state.notify_session_token(None);
            Some(state.build_snapshot(&guard))
        } else {
            None
        }
    };
    if let Some(snapshot) = maybe_snapshot {
        state.emit_snapshot(app, &snapshot);
    }
    err_msg
}

pub fn percent_encode_path_segment(value: &str) -> String {
    let mut out = String::with_capacity(value.len());
    for byte in value.as_bytes() {
        let ch = *byte as char;
        if ch.is_ascii_alphanumeric() || matches!(ch, '-' | '_' | '.' | '~') {
            out.push(ch);
        } else {
            use std::fmt::Write;
            let _ = write!(&mut out, "%{byte:02X}");
        }
    }
    out
}

pub async fn ensure_session_token(
    state: &Arc<SharedState>,
    app: &AppHandle,
) -> Result<String, String> {
    let snapshot_to_emit = {
        let mut guard = state.inner.lock().await;
        if let Some(token) = guard.session_token.clone() {
            return Ok(token);
        }
        if guard.phase == ConnectionPhase::Connected {
            guard.phase = if guard
                .usb_device
                .as_ref()
                .map(|d| d.tunnels_active)
                .unwrap_or(false)
            {
                ConnectionPhase::WaitingForHandshake
            } else {
                ConnectionPhase::WaitingForDevice
            };
            guard.last_status = None;
            guard.connected_device = None;
            guard.last_error = Some(
                "Pairing session ended on desktop; waiting for phone handshake.".to_string(),
            );
            Some(state.build_snapshot(&guard))
        } else {
            None
        }
    };
    if let Some(snapshot) = snapshot_to_emit {
        state.emit_snapshot(app, &snapshot);
    }
    Err("Not paired with phone".to_string())
}

pub fn format_http_error(status_code: StatusCode, body_text: &str) -> String {
    serde_json::from_str::<ApiErrorResponse>(body_text)
        .map(|e| format!("HTTP {status_code}: {} ({})", e.message, e.error))
        .unwrap_or_else(|_| format!("HTTP {status_code}: {body_text}"))
}

pub async fn authed_json<T, B>(
    state: &Arc<SharedState>,
    app: &AppHandle,
    method: Method,
    path: &str,
    body: Option<&B>,
    record_error_in_snapshot: bool,
) -> Result<T, String>
where
    T: DeserializeOwned,
    B: Serialize + ?Sized,
{
    authed_json_with_client(
        &state.http_client,
        state,
        app,
        method,
        path,
        body,
        record_error_in_snapshot,
    )
    .await
}

async fn authed_json_with_client<T, B>(
    client: &reqwest::Client,
    state: &Arc<SharedState>,
    app: &AppHandle,
    method: Method,
    path: &str,
    body: Option<&B>,
    record_error_in_snapshot: bool,
) -> Result<T, String>
where
    T: DeserializeOwned,
    B: Serialize + ?Sized,
{
    let token = ensure_session_token(state, app).await?;
    authed_json_with_token(
        client,
        state,
        app,
        &token,
        method,
        path,
        body,
        record_error_in_snapshot,
    )
    .await
}

async fn authed_json_with_token<T, B>(
    client: &reqwest::Client,
    state: &Arc<SharedState>,
    app: &AppHandle,
    token: &str,
    method: Method,
    path: &str,
    body: Option<&B>,
    record_error_in_snapshot: bool,
) -> Result<T, String>
where
    T: DeserializeOwned,
    B: Serialize + ?Sized,
{
    let url = format!("{PHONE_API_BASE}{path}");

    let mut builder = client.request(method, &url).bearer_auth(token);
    if let Some(payload) = body {
        builder = builder.json(payload);
    }

    let response = match builder.send().await {
        Ok(resp) => resp,
        Err(e) => {
            let err_msg = format!("Failed to reach phone API at {PHONE_API_BASE}{path}: {e}");
            if record_error_in_snapshot {
                return Err(handle_transport_disconnect(state, app, token, err_msg).await);
            }
            return Err(err_msg);
        }
    };

    let status_code = response.status();
    if status_code == StatusCode::UNAUTHORIZED {
        return Err(handle_unauthorized(state, app).await);
    }

    if !status_code.is_success() {
        let text = response.text().await.unwrap_or_default();
        let err_msg = format_http_error(status_code, &text);
        if record_error_in_snapshot {
            let snapshot = {
                let mut guard = state.inner.lock().await;
                guard.last_error = Some(err_msg.clone());
                state.build_snapshot(&guard)
            };
            state.emit_snapshot(app, &snapshot);
        }
        return Err(err_msg);
    }

    response
        .json::<T>()
        .await
        .map_err(|e| format!("Invalid JSON from {path}: {e}"))
}

pub async fn refresh_status_internal(
    state: &Arc<SharedState>,
    app: &AppHandle,
) -> Result<DeviceStatusResponse, String> {
    let used_token = ensure_session_token(state, app).await?;
    let status_payload: DeviceStatusResponse = authed_json_with_token::<DeviceStatusResponse, ()>(
        &state.http_client,
        state,
        app,
        &used_token,
        Method::GET,
        "/api/status",
        None,
        true,
    )
    .await?;

    let maybe_snapshot = {
        let mut guard = state.inner.lock().await;
        if guard.session_token.as_deref() == Some(used_token.as_str()) {
            guard.last_status = Some(status_payload.clone());
            guard.last_error = None;
            guard.phase = ConnectionPhase::Connected;
            Some(state.build_snapshot(&guard))
        } else {
            None
        }
    };
    if let Some(snapshot) = maybe_snapshot {
        state.emit_snapshot(app, &snapshot);
    }

    Ok(status_payload)
}

const HEALTH_PROBE_INTERVAL: Duration = Duration::from_secs(5);
const HEALTH_PROBE_RETRY_INTERVAL: Duration = Duration::from_secs(1);
const HEALTH_PROBE_TIMEOUT: Duration = Duration::from_secs(2);
const HEALTH_PROBE_FAILURE_THRESHOLD: u8 = 2;

pub fn spawn_health_probe(state: Arc<SharedState>, app: AppHandle) {
    if !state.try_mark_health_probe_started() {
        return;
    }

    let mut shutdown_rx = state.subscribe_shutdown();
    let mut session_rx = state.subscribe_session();

    tauri::async_runtime::spawn(async move {
        let mut consecutive_failures: u8 = 0;

        loop {
            let maybe_token = session_rx.borrow().clone();
            let Some(token) = maybe_token else {
                consecutive_failures = 0;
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

            let wait_duration = if consecutive_failures > 0 {
                HEALTH_PROBE_RETRY_INTERVAL
            } else {
                HEALTH_PROBE_INTERVAL
            };

            let woken_early = tokio::select! {
                changed = shutdown_rx.changed() => {
                    if changed.is_err() || *shutdown_rx.borrow() {
                        break;
                    }
                    false
                }
                changed = session_rx.changed() => {
                    if changed.is_err() {
                        break;
                    }
                    consecutive_failures = 0;
                    continue;
                }
                _ = state.wait_health_probe_wake() => true,
                _ = tokio::time::sleep(wait_duration) => false,
            };

            let _ = woken_early;
            if *shutdown_rx.borrow() {
                break;
            }
            if session_rx.borrow().as_deref() != Some(token.as_str()) {
                consecutive_failures = 0;
                continue;
            }

            let url = format!("{PHONE_API_BASE}/api/status");
            let probe_res = state
                .http_client
                .get(&url)
                .bearer_auth(&token)
                .timeout(HEALTH_PROBE_TIMEOUT)
                .send()
                .await;

            match probe_res {
                Ok(resp) if resp.status() == StatusCode::UNAUTHORIZED => {
                    consecutive_failures = 0;
                    let _ = handle_unauthorized(&state, &app).await;
                }
                Ok(resp) if resp.status().is_success() => {
                    consecutive_failures = 0;
                    if let Ok(status_payload) = resp.json::<DeviceStatusResponse>().await {
                        let maybe_snapshot = {
                            let mut guard = state.inner.lock().await;
                            if guard.session_token.as_deref() == Some(token.as_str()) {
                                let changed = guard.last_status.as_ref() != Some(&status_payload)
                                    || guard.last_error.is_some();
                                guard.last_status = Some(status_payload);
                                guard.last_error = None;
                                if changed {
                                    Some(state.build_snapshot(&guard))
                                } else {
                                    None
                                }
                            } else {
                                None
                            }
                        };
                        if let Some(snapshot) = maybe_snapshot {
                            state.emit_snapshot(&app, &snapshot);
                        }
                    }
                }
                Ok(resp) => {
                    consecutive_failures = consecutive_failures.saturating_add(1);
                    if consecutive_failures >= HEALTH_PROBE_FAILURE_THRESHOLD {
                        let status = resp.status();
                        let _ = handle_transport_disconnect(
                            &state,
                            &app,
                            &token,
                            format!("Phone server stopped (HTTP {status} from /api/status)"),
                        )
                        .await;
                        consecutive_failures = 0;
                    }
                }
                Err(err) => {
                    consecutive_failures = consecutive_failures.saturating_add(1);
                    if consecutive_failures >= HEALTH_PROBE_FAILURE_THRESHOLD {
                        let _ = handle_transport_disconnect(
                            &state,
                            &app,
                            &token,
                            format!("Phone server stopped ({err})"),
                        )
                        .await;
                        consecutive_failures = 0;
                    }
                }
            }
        }
    });
}

pub async fn fetch_tasks_internal(
    state: &Arc<SharedState>,
    app: &AppHandle,
    refresh: bool,
) -> Result<TasksResponse, String> {
    let path = if refresh {
        "/api/tasks?refresh=true"
    } else {
        "/api/tasks"
    };
    authed_json::<TasksResponse, ()>(state, app, Method::GET, path, None, false).await
}

pub async fn fetch_models_internal(
    state: &Arc<SharedState>,
    app: &AppHandle,
    refresh: bool,
) -> Result<ModelsResponse, String> {
    let path = if refresh {
        "/api/models?refresh=true"
    } else {
        "/api/models"
    };
    authed_json::<ModelsResponse, ()>(state, app, Method::GET, path, None, false).await
}

pub async fn get_hf_token_status_internal(
    state: &Arc<SharedState>,
    app: &AppHandle,
) -> Result<HfTokenStatusResponse, String> {
    authed_json::<HfTokenStatusResponse, ()>(state, app, Method::GET, "/api/hf-token", None, false)
        .await
}

pub async fn set_hf_token_internal(
    state: &Arc<SharedState>,
    app: &AppHandle,
    token: String,
) -> Result<HfTokenStatusResponse, String> {
    let trimmed = token.trim().to_string();
    if trimmed.is_empty() {
        return Err("Hugging Face token cannot be empty".to_string());
    }
    let payload = SetHfTokenRequest { token: trimmed };
    authed_json(
        state,
        app,
        Method::PUT,
        "/api/hf-token",
        Some(&payload),
        false,
    )
    .await
}

pub async fn clear_hf_token_internal(
    state: &Arc<SharedState>,
    app: &AppHandle,
) -> Result<HfTokenStatusResponse, String> {
    authed_json::<HfTokenStatusResponse, ()>(
        state,
        app,
        Method::DELETE,
        "/api/hf-token",
        None,
        false,
    )
    .await
}

pub async fn get_model_download_status_internal(
    state: &Arc<SharedState>,
    app: &AppHandle,
    model_name: &str,
) -> Result<ModelDownloadStatusDto, String> {
    let encoded = percent_encode_path_segment(model_name);
    let path = format!("/api/models/{encoded}/download");
    authed_json::<ModelDownloadStatusDto, ()>(state, app, Method::GET, &path, None, false).await
}

pub async fn start_model_download_internal(
    state: &Arc<SharedState>,
    app: &AppHandle,
    model_name: &str,
    task_id: Option<String>,
) -> Result<DownloadActionResponse, String> {
    let encoded = percent_encode_path_segment(model_name);
    let path = format!("/api/models/{encoded}/download");
    let payload = StartDownloadRequest {
        task_id,
        include_extra_data_files: true,
    };
    authed_json(state, app, Method::POST, &path, Some(&payload), false).await
}

pub async fn cancel_model_download_internal(
    state: &Arc<SharedState>,
    app: &AppHandle,
    model_name: &str,
) -> Result<DownloadActionResponse, String> {
    let encoded = percent_encode_path_segment(model_name);
    let path = format!("/api/models/{encoded}/download");
    authed_json::<DownloadActionResponse, ()>(state, app, Method::DELETE, &path, None, false).await
}

pub async fn delete_model_internal(
    state: &Arc<SharedState>,
    app: &AppHandle,
    model_name: &str,
) -> Result<DeleteModelResponse, String> {
    let encoded = percent_encode_path_segment(model_name);
    let path = format!("/api/models/{encoded}");
    authed_json::<DeleteModelResponse, ()>(state, app, Method::DELETE, &path, None, false).await
}

pub async fn fetch_runtime_state_internal(
    state: &Arc<SharedState>,
    app: &AppHandle,
) -> Result<ModelRuntimeResponse, String> {
    authed_json::<ModelRuntimeResponse, ()>(state, app, Method::GET, "/api/models/runtime", None, false)
        .await
}

pub async fn load_model_internal(
    state: &Arc<SharedState>,
    app: &AppHandle,
    model_name: &str,
    task_id: Option<String>,
    force_unload_existing: bool,
    max_tokens: Option<i32>,
    force: bool,
) -> Result<LoadModelResponse, String> {
    let encoded = percent_encode_path_segment(model_name);
    let path = format!("/api/models/{encoded}/load");
    let payload = LoadModelRequest {
        task_id,
        force_unload_existing,
        max_tokens,
        force,
    };
    let result: Result<LoadModelResponse, String> = authed_json_with_client(
        &state.long_http_client,
        state,
        app,
        Method::POST,
        &path,
        Some(&payload),
        false,
    )
    .await;
    let _ = refresh_status_internal(state, app).await;
    result
}

pub async fn unload_model_internal(
    state: &Arc<SharedState>,
    app: &AppHandle,
) -> Result<UnloadModelResponse, String> {
    let res: Result<UnloadModelResponse, String> = authed_json_with_client::<UnloadModelResponse, ()>(
        &state.long_http_client,
        state,
        app,
        Method::POST,
        "/api/models/unload",
        None,
        false,
    )
    .await;
    let _ = refresh_status_internal(state, app).await;
    res
}

pub async fn sync_chats_internal(
    state: &Arc<SharedState>,
    app: &AppHandle,
) -> Result<Vec<ChatSummary>, String> {
    let pending = state.chat_history.pending_deletions();
    for chat_id in pending {
        let encoded = percent_encode_path_segment(&chat_id);
        let path = format!("/api/chats/{encoded}");
        match authed_json::<DeleteChatResponse, ()>(state, app, Method::DELETE, &path, None, false).await {
            Ok(_) => state.chat_history.mark_deletion_synced(&chat_id),
            Err(err) if err.contains("HTTP 404") => state.chat_history.mark_deletion_synced(&chat_id),
            Err(_) => {}
        }
    }

    let unsynced = state.chat_history.unsynced_details();
    for detail in unsynced {
        let chat_id = detail.chat.id.clone();
        let req = CreateChatRequest {
            id: Some(detail.chat.id),
            title: Some(detail.chat.title),
            model_id: Some(detail.chat.model_id),
            task_id: Some(detail.chat.task_id),
            system_prompt: Some(detail.chat.system_prompt),
            settings: Some(detail.chat.settings),
            pinned: Some(detail.chat.pinned),
            created_at: Some(detail.chat.created_at),
            updated_at: Some(detail.chat.updated_at),
            messages: detail.messages,
        };
        if authed_json::<ChatDetailResponse, _>(state, app, Method::POST, "/api/chats", Some(&req), false)
            .await
            .is_ok()
        {
            state.chat_history.mark_synced(&chat_id);
        }
    }

    let list: ChatListResponse = authed_json::<ChatListResponse, ()>(
        state,
        app,
        Method::GET,
        "/api/chats?limit=200&offset=0",
        None,
        false,
    )
    .await?;

    Ok(state.chat_history.apply_phone_list(list.chats))
}

pub async fn get_chat_detail_internal(
    state: &Arc<SharedState>,
    app: &AppHandle,
    chat_id: &str,
) -> Result<ChatDetailResponse, String> {
    let has_token = {
        let guard = state.inner.lock().await;
        guard.session_token.is_some()
    };
    if has_token {
        let encoded = percent_encode_path_segment(chat_id);
        let path = format!("/api/chats/{encoded}");
        if let Ok(detail) = authed_json::<ChatDetailResponse, ()>(state, app, Method::GET, &path, None, false).await {
            state.chat_history.upsert_detail(detail.clone(), true);
            return Ok(detail);
        }
    }
    state
        .chat_history
        .get_detail(chat_id)
        .ok_or_else(|| "Chat not found locally and phone is not connected.".to_string())
}

pub async fn create_chat_internal(
    state: &Arc<SharedState>,
    app: &AppHandle,
    req: CreateChatRequest,
) -> Result<ChatDetailResponse, String> {
    let detail: ChatDetailResponse = authed_json(
        state,
        app,
        Method::POST,
        "/api/chats",
        Some(&req),
        false,
    )
    .await?;
    state.chat_history.upsert_detail(detail.clone(), true);
    Ok(detail)
}

pub async fn update_chat_internal(
    state: &Arc<SharedState>,
    app: &AppHandle,
    chat_id: &str,
    req: UpdateChatRequest,
) -> Result<ChatRecord, String> {
    let has_token = {
        let guard = state.inner.lock().await;
        guard.session_token.is_some()
    };
    if has_token {
        let encoded = percent_encode_path_segment(chat_id);
        let path = format!("/api/chats/{encoded}");
        match authed_json::<ChatRecord, _>(state, app, Method::PATCH, &path, Some(&req), false).await {
            Ok(updated) => {
                state.chat_history.upsert_record(updated.clone(), true);
                return Ok(updated);
            }
            Err(err) if err.contains("HTTP 404") || err.contains("HTTP 405") => {
                if let Some(detail) = state.chat_history.get_detail(chat_id) {
                    let create_req = CreateChatRequest {
                        id: Some(detail.chat.id),
                        title: Some(detail.chat.title),
                        model_id: Some(detail.chat.model_id),
                        task_id: Some(detail.chat.task_id),
                        system_prompt: Some(detail.chat.system_prompt),
                        settings: Some(detail.chat.settings),
                        pinned: Some(detail.chat.pinned),
                        created_at: Some(detail.chat.created_at),
                        updated_at: Some(detail.chat.updated_at),
                        messages: detail.messages,
                    };
                    if authed_json::<ChatDetailResponse, _>(
                        state,
                        app,
                        Method::POST,
                        "/api/chats",
                        Some(&create_req),
                        false,
                    )
                    .await
                    .is_ok()
                    {
                        if let Ok(updated) = authed_json::<ChatRecord, _>(
                            state,
                            app,
                            Method::PATCH,
                            &path,
                            Some(&req),
                            false,
                        )
                        .await
                        {
                            state.chat_history.upsert_record(updated.clone(), true);
                            return Ok(updated);
                        }
                    }
                }
                if let Some(local) = state.chat_history.patch_local(chat_id, &req) {
                    return Ok(local);
                }
                return Err(err);
            }
            Err(err) => {
                if (err.contains("Failed to reach phone") || err.contains("Not paired"))
                    && state.chat_history.get_detail(chat_id).is_some()
                {
                    if let Some(local) = state.chat_history.patch_local(chat_id, &req) {
                        return Ok(local);
                    }
                }
                return Err(err);
            }
        }
    }

    state
        .chat_history
        .patch_local(chat_id, &req)
        .ok_or_else(|| format!("Chat '{chat_id}' not found."))
}

pub async fn delete_chat_internal(
    state: &Arc<SharedState>,
    app: &AppHandle,
    chat_id: &str,
) -> Result<(), String> {
    let has_token = {
        let guard = state.inner.lock().await;
        guard.session_token.is_some()
    };
    if has_token {
        let encoded = percent_encode_path_segment(chat_id);
        let path = format!("/api/chats/{encoded}");
        match authed_json::<DeleteChatResponse, ()>(state, app, Method::DELETE, &path, None, false).await {
            Ok(_) => {
                state.chat_history.remove_chat(chat_id, false);
                return Ok(());
            }
            Err(err) if err.contains("HTTP 404") => {
                state.chat_history.remove_chat(chat_id, false);
                return Ok(());
            }
            Err(err) => {
                if !err.contains("Failed to reach phone") && !err.contains("Not paired") {
                    return Err(err);
                }
            }
        }
    }
    state.chat_history.remove_chat(chat_id, true);
    Ok(())
}

pub async fn clear_all_chats_internal(
    state: &Arc<SharedState>,
    app: &AppHandle,
) -> Result<(), String> {
    let _: ClearChatsResponse = authed_json::<ClearChatsResponse, ()>(
        state,
        app,
        Method::DELETE,
        "/api/chats",
        None,
        false,
    )
    .await?;
    state.chat_history.clear_all();
    Ok(())
}

pub async fn search_chats_internal(
    state: &Arc<SharedState>,
    app: &AppHandle,
    query: &str,
) -> Result<Vec<ChatSummary>, String> {
    let has_token = {
        let guard = state.inner.lock().await;
        guard.session_token.is_some()
    };
    if has_token {
        let encoded = percent_encode_path_segment(query);
        let path = format!("/api/chats/search?q={encoded}&limit=100");
        if let Ok(resp) = authed_json::<ChatListResponse, ()>(state, app, Method::GET, &path, None, false).await {
            return Ok(resp.chats);
        }
    }
    Ok(state.chat_history.search_local(query))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn encodes_model_name_path_segments() {
        assert_eq!(
            percent_encode_path_segment("Gemma-4-E2B-it"),
            "Gemma-4-E2B-it"
        );
        assert_eq!(
            percent_encode_path_segment("Qwen2.5 1.5B/q8"),
            "Qwen2.5%201.5B%2Fq8"
        );
    }

    #[test]
    fn deserializes_tasks_and_models_payloads() {
        let tasks_json = r#"{
            "allowlistSource": "bundled",
            "tasks": [
                {
                    "id": "llm_chat",
                    "label": "AI Chat",
                    "shortDescription": "Chat",
                    "description": "Chat with LLM",
                    "supported": true,
                    "unsupportedReason": null,
                    "modelCount": 5
                }
            ]
        }"#;
        let tasks: TasksResponse = serde_json::from_str(tasks_json).expect("tasks json");
        assert_eq!(tasks.allowlist_source, "bundled");
        assert_eq!(tasks.tasks.len(), 1);
        assert!(tasks.tasks[0].supported);

        let models_json = r#"{
            "allowlistSource": "bundled",
            "freeStorageMb": 14320,
            "hfTokenConfigured": true,
            "loadedModel": null,
            "models": [
                {
                    "name": "Gemma3-1B-IT",
                    "normalizedName": "Gemma3_1B_IT",
                    "modelId": "litert-community/Gemma3-1B-IT",
                    "displayName": "Gemma3-1B-IT",
                    "description": "Compact 1B model",
                    "sizeInBytes": 554661246,
                    "totalBytes": 554661246,
                    "minDeviceMemoryInGb": 4,
                    "recommendedForDevice": true,
                    "taskIds": ["llm_chat", "llm_prompt_lab"],
                    "bestForTaskIds": ["llm_chat"],
                    "supportsImage": false,
                    "supportsAudio": false,
                    "isZip": false,
                    "recommendedMaxTokens": 1024,
                    "defaultBackend": "CPU",
                    "downloadUrl": "https://huggingface.co/example/model.litertlm",
                    "downloadFileName": "model.litertlm",
                    "version": "main",
                    "loaded": false,
                    "downloadStatus": {
                        "status": "NOT_DOWNLOADED",
                        "receivedBytes": 0,
                        "totalBytes": 554661246,
                        "bytesPerSecond": 0,
                        "remainingMs": 0,
                        "progressPercent": 0.0,
                        "errorMessage": null,
                        "authError": null,
                        "failureReason": null,
                        "updatedAtMs": 123456
                    }
                }
            ]
        }"#;
        let models: ModelsResponse = serde_json::from_str(models_json).expect("models json");
        assert!(models.hf_token_configured);
        assert_eq!(models.free_storage_mb, Some(14320));
        assert_eq!(models.models.len(), 1);
        assert!(models.models[0].recommended_for_device);
    }

    #[test]
    fn deserializes_runtime_load_and_unload_payloads() {
        let load_json = r#"{
            "loaded": true,
            "runtime": {
                "state": "LOADED",
                "modelName": "Qwen2.5-1.5B-Instruct",
                "taskId": "llm_chat",
                "backend": "CPU",
                "maxTokens": 1536,
                "loadDurationMs": 4812,
                "supportImage": false,
                "supportAudio": false,
                "preflight": {
                    "canLoad": true,
                    "availMemMb": 3120,
                    "totalMemMb": 5600,
                    "estimatedRequiredMb": 2496,
                    "lowMemory": false,
                    "thermalStatus": "NONE",
                    "thermalStatusCode": 0,
                    "thermalHeadroom": 1.0,
                    "warning": null,
                    "reason": null
                },
                "lastError": null,
                "updatedAtMs": 999999
            },
            "message": "Loaded cleanly"
        }"#;
        let load_res: LoadModelResponse = serde_json::from_str(load_json).expect("load json");
        assert!(load_res.loaded);
        assert_eq!(load_res.runtime.state, "LOADED");
        assert_eq!(
            load_res.runtime.model_name.as_deref(),
            Some("Qwen2.5-1.5B-Instruct")
        );
        assert_eq!(load_res.runtime.backend.as_deref(), Some("CPU"));
        assert!(!load_res.runtime.support_image);

        let unload_json = r#"{
            "unloaded": true,
            "previousModelName": "Qwen2.5-1.5B-Instruct",
            "runtime": {
                "state": "IDLE",
                "modelName": null,
                "taskId": null,
                "backend": null,
                "maxTokens": null,
                "loadDurationMs": null,
                "supportImage": false,
                "supportAudio": false,
                "preflight": {
                    "canLoad": true,
                    "availMemMb": 3400,
                    "totalMemMb": 5600,
                    "estimatedRequiredMb": 0,
                    "lowMemory": false,
                    "thermalStatus": "MODERATE",
                    "thermalStatusCode": 2,
                    "thermalHeadroom": 0.7,
                    "warning": "Thermal status is MODERATE",
                    "reason": null
                },
                "lastError": null,
                "updatedAtMs": 1000001
            },
            "message": "Unloaded"
        }"#;
        let unload_res: UnloadModelResponse =
            serde_json::from_str(unload_json).expect("unload json");
        assert!(unload_res.unloaded);
        assert_eq!(unload_res.runtime.state, "IDLE");
        assert_eq!(
            unload_res.runtime.preflight.thermal_status,
            "MODERATE"
        );
    }

    #[test]
    fn deserializes_preflight_breakdown_warning_and_soft_guard_error() {
        let warn_load_json = r#"{
            "loaded": true,
            "runtime": {
                "state": "LOADED",
                "modelName": "Gemma3-1B-IT",
                "taskId": "llm_chat",
                "backend": "CPU",
                "maxTokens": 1024,
                "loadDurationMs": 2345,
                "supportImage": false,
                "supportAudio": false,
                "preflight": {
                    "canLoad": true,
                    "availMemMb": 1800,
                    "totalMemMb": 5641,
                    "estimatedRequiredMb": 1152,
                    "modelFileSizeMb": 529,
                    "modelWeightsEstimateMb": 688,
                    "kvCacheEstimateMb": 128,
                    "runtimeOverheadMb": 300,
                    "androidReserveMb": 400,
                    "usableAvailMb": 1400,
                    "estimateMaxTokens": 1024,
                    "lowMemory": true,
                    "thermalStatus": "NONE",
                    "thermalStatusCode": 0,
                    "thermalHeadroom": 1.0,
                    "warning": "low memory, expect slowness (est. 1152 MB vs 1400 MB usable)",
                    "reason": null
                },
                "lastError": null,
                "updatedAtMs": 1000010
            },
            "warning": "low memory, expect slowness (est. 1152 MB vs 1400 MB usable)",
            "message": "Loaded Gemma3-1B-IT cleanly"
        }"#;
        let load_res: LoadModelResponse =
            serde_json::from_str(warn_load_json).expect("warn load json");
        assert!(load_res.loaded);
        assert_eq!(load_res.runtime.max_tokens, Some(1024));
        assert_eq!(
            load_res.warning.as_deref(),
            Some("low memory, expect slowness (est. 1152 MB vs 1400 MB usable)")
        );
        assert_eq!(load_res.runtime.preflight.model_file_size_mb, Some(529));
        assert_eq!(
            load_res.runtime.preflight.model_weights_estimate_mb,
            Some(688)
        );
        assert_eq!(load_res.runtime.preflight.kv_cache_estimate_mb, Some(128));
        assert_eq!(load_res.runtime.preflight.runtime_overhead_mb, Some(300));
        assert_eq!(load_res.runtime.preflight.android_reserve_mb, Some(400));
        assert_eq!(load_res.runtime.preflight.usable_avail_mb, Some(1400));
        assert_eq!(load_res.runtime.preflight.estimate_max_tokens, Some(1024));

        let err_json = r#"{
            "error": "insufficient_ram",
            "message": "Estimated RAM 1980 MB exceeds usable free RAM 1400 MB",
            "canForce": true,
            "preflight": {
                "canLoad": false,
                "availMemMb": 1800,
                "totalMemMb": 5641,
                "estimatedRequiredMb": 1980,
                "modelFileSizeMb": 1100,
                "modelWeightsEstimateMb": 1430,
                "kvCacheEstimateMb": 256,
                "runtimeOverheadMb": 300,
                "androidReserveMb": 400,
                "usableAvailMb": 1400,
                "estimateMaxTokens": 2048,
                "lowMemory": true,
                "thermalStatus": "NONE",
                "thermalStatusCode": 0,
                "warning": null,
                "reason": "Estimated RAM 1980 MB exceeds usable free RAM 1400 MB"
            }
        }"#;
        let api_err: ApiErrorResponse = serde_json::from_str(err_json).expect("api err json");
        assert_eq!(api_err.error, "insufficient_ram");
        assert!(api_err.can_force);
        assert_eq!(
            api_err.preflight.as_ref().and_then(|p| p.kv_cache_estimate_mb),
            Some(256)
        );
        let formatted = format_http_error(StatusCode::INSUFFICIENT_STORAGE, err_json);
        assert!(formatted.contains("(insufficient_ram)"));
    }
}
