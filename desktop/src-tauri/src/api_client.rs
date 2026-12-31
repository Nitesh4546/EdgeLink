use crate::chat_history::PendingChatEdit;
use crate::models::{
    ApiErrorResponse, ChatDetailResponse, ChatListResponse, ChatRecord, ChatSummary,
    ClearChatsResponse, ConnectionPhase, CreateChatRequest, DeleteChatResponse,
    DeleteModelResponse, DeviceStatusResponse, DownloadActionResponse, HfTokenStatusResponse,
    LoadModelRequest, LoadModelResponse, ModelDownloadStatusDto, ModelRuntimeResponse,
    ModelsResponse, SetHfTokenRequest, StartDownloadRequest, TasksResponse,
    UnloadModelResponse, UpdateChatRequest,
};
use crate::state::{RuntimeState, SharedState};
use reqwest::{Method, StatusCode};
use serde::de::DeserializeOwned;
use serde::Serialize;
use std::collections::{HashMap, HashSet};
use std::future::Future;
use std::sync::Arc;
use std::time::Duration;
use tauri::AppHandle;

pub const PHONE_API_BASE: &str = "http://127.0.0.1:8080";

fn mark_session_unauthorized(guard: &mut RuntimeState, used_token: &str) -> bool {
    if guard.session_token.as_deref() != Some(used_token) {
        return false;
    }
    guard.session_token = None;
    guard.last_status = None;
    guard.connected_device = None;
    guard.phase = ConnectionPhase::StaleToken;
    guard.last_error = Some(
        "Session token was rejected (HTTP 401). Waiting for phone to re-pair.".to_string(),
    );
    true
}

pub async fn handle_unauthorized(state: &Arc<SharedState>, app: &AppHandle, used_token: &str) -> String {
    let maybe_snapshot = {
        let mut guard = state.inner.lock().await;
        if mark_session_unauthorized(&mut guard, used_token) {
            state.notify_session_token(None);
            Some(state.build_snapshot(&guard))
        } else {
            None
        }
    };
    if let Some(snapshot) = maybe_snapshot {
        state.emit_snapshot(app, &snapshot);
    }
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

pub(crate) async fn authed_json_with_token<T, B>(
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
        return Err(handle_unauthorized(state, app, token).await);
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
                    let _ = handle_unauthorized(&state, &app, &token).await;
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

const CHAT_PAGE_SIZE: usize = 200;
const CHAT_SYNC_SESSION_CHANGED: &str = "Phone connection changed during chat history sync.";

async fn fetch_all_chat_pages<F>(
    mut fetch_page: impl FnMut(usize) -> F,
) -> Result<Vec<ChatSummary>, String>
where
    F: Future<Output = Result<ChatListResponse, String>>,
{
    let mut chats = Vec::new();
    let mut seen_ids = HashSet::new();
    let mut total = None;
    loop {
        let offset = chats.len();
        let page = fetch_page(offset).await?;
        let next_offset = offset + page.chats.len();

        // A shifting offset list or a page that makes no progress is unsafe for deletion checks.
        if page.offset != offset
            || page.total != *total.get_or_insert(page.total)
            || next_offset > page.total
            || page.has_more != (next_offset < page.total)
            || (page.has_more && page.chats.is_empty())
            || page
                .chats
                .iter()
                .any(|chat| !seen_ids.insert(chat.id.clone()))
        {
            return Err(
                "Phone chat history changed during sync or returned an incomplete page.".to_string(),
            );
        }

        chats.extend(page.chats);
        if !page.has_more {
            return Ok(chats);
        }
    }
}

async fn chat_sync_request<T, B>(
    state: &Arc<SharedState>,
    app: &AppHandle,
    token: &str,
    method: Method,
    path: &str,
    body: Option<&B>,
) -> Result<T, String>
where
    T: DeserializeOwned,
    B: Serialize + ?Sized,
{
    if state.inner.lock().await.session_token.as_deref() != Some(token) {
        return Err(CHAT_SYNC_SESSION_CHANGED.to_string());
    }
    authed_json_with_token(&state.http_client, state, app, token, method, path, body, false).await
}

async fn replay_chat_edits<F>(
    chats: &mut [ChatSummary],
    pending: &HashMap<String, PendingChatEdit>,
    mut send_patch: impl FnMut(String, UpdateChatRequest) -> F,
) where
    F: Future<Output = Result<ChatRecord, String>>,
{
    for chat in chats {
        let Some(edit) = pending.get(&chat.id) else {
            continue;
        };
        let patch = edit.patch_for(chat);
        if patch.title.is_none() && patch.pinned.is_none() {
            continue;
        }
        if let Ok(updated) = send_patch(chat.id.clone(), patch).await {
            chat.title = updated.title;
            chat.pinned = updated.pinned;
            chat.updated_at = updated.updated_at;
        }
    }
}

pub async fn sync_chats_internal(
    state: &Arc<SharedState>,
    app: &AppHandle,
) -> Result<Vec<ChatSummary>, String> {
    let _sync_guard = state.chat_sync_lock.lock().await;
    let token = ensure_session_token(state, app).await?;
    let mut synced_deletions = HashSet::new();
    for chat_id in state.chat_history.pending_deletions() {
        let encoded = percent_encode_path_segment(&chat_id);
        let path = format!("/api/chats/{encoded}");
        let result =
            chat_sync_request::<DeleteChatResponse, ()>(state, app, &token, Method::DELETE, &path, None)
                .await;
        if result.is_ok() || result.is_err_and(|err| err.contains("HTTP 404")) {
            synced_deletions.insert(chat_id);
        }
    }

    let mut synced_uploads = HashSet::new();
    for detail in state.chat_history.unsynced_details() {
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
        if chat_sync_request::<ChatDetailResponse, _>(
            state,
            app,
            &token,
            Method::POST,
            "/api/chats",
            Some(&req),
        )
        .await
        .is_ok()
        {
            synced_uploads.insert(chat_id);
        }
    }

    let mut chats = fetch_all_chat_pages(|offset| {
        let token = &token;
        async move {
            let path = format!("/api/chats?limit={CHAT_PAGE_SIZE}&offset={offset}");
            chat_sync_request::<ChatListResponse, ()>(state, app, token, Method::GET, &path, None)
                .await
        }
    })
    .await?;

    replay_chat_edits(
        &mut chats,
        &state.chat_history.pending_edits(),
        |chat_id, patch| {
            let token = &token;
            async move {
                let path = format!("/api/chats/{}", percent_encode_path_segment(&chat_id));
                chat_sync_request(state, app, token, Method::PATCH, &path, Some(&patch)).await
            }
        },
    )
    .await;

    // Keep local acknowledgments and deletion reconciliation together after the final page.
    let session = state.inner.lock().await;
    if session.session_token.as_deref() != Some(token.as_str()) {
        return Err(CHAT_SYNC_SESSION_CHANGED.to_string());
    }
    state
        .chat_history
        .apply_phone_list(chats, &synced_deletions, &synced_uploads)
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
        if let Ok(mut detail) =
            authed_json::<ChatDetailResponse, ()>(state, app, Method::GET, &path, None, false).await
        {
            detail.chat = state.chat_history.upsert_detail(detail.clone(), true);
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
    let _sync_guard = state.chat_sync_lock.lock().await;
    let has_token = {
        let guard = state.inner.lock().await;
        guard.session_token.is_some()
    };
    if has_token {
        let encoded = percent_encode_path_segment(chat_id);
        let path = format!("/api/chats/{encoded}");
        match authed_json::<ChatRecord, _>(state, app, Method::PATCH, &path, Some(&req), false).await {
            Ok(updated) => {
                return state.chat_history.confirm_remote_edit(updated, &req);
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
                            return state.chat_history.confirm_remote_edit(updated, &req);
                        }
                    }
                }
                if let Some(local) = state.chat_history.patch_local(chat_id, &req)? {
                    return Ok(local);
                }
                return Err(err);
            }
            Err(err) => {
                if err.contains("Failed to reach phone")
                    || err.contains("Not paired")
                    || err.contains("HTTP 401")
                {
                    if let Some(local) = state.chat_history.patch_local(chat_id, &req)? {
                        return Ok(local);
                    }
                }
                return Err(err);
            }
        }
    }

    state
        .chat_history
        .patch_local(chat_id, &req)?
        .ok_or_else(|| format!("Chat '{chat_id}' not found."))
}

pub async fn delete_chat_internal(
    state: &Arc<SharedState>,
    app: &AppHandle,
    chat_id: &str,
) -> Result<(), String> {
    let _sync_guard = state.chat_sync_lock.lock().await;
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
    let _sync_guard = state.chat_sync_lock.lock().await;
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
            return Ok(state.chat_history.merge_phone_search(resp.chats, query));
        }
    }
    Ok(state.chat_history.search_local(query))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::chat_history::ChatHistoryCache;
    use crate::models::ChatSettings;
    use std::{fs, future::ready};

    #[tokio::test]
    async fn stale_unauthorized_response_does_not_clear_repaired_session() {
        let dir = std::env::temp_dir().join(SharedState::generate_random_hex(12));
        let state = SharedState::new(dir.clone(), dir);
        let mut session = state.inner.lock().await;
        session.phase = ConnectionPhase::Connected;
        session.session_token = Some("replacement-token".into());

        assert!(!mark_session_unauthorized(&mut session, "old-token"));
        assert_eq!(session.session_token.as_deref(), Some("replacement-token"));
        assert_eq!(session.phase, ConnectionPhase::Connected);
        assert!(session.last_error.is_none());

        assert!(mark_session_unauthorized(&mut session, "replacement-token"));
        assert!(session.session_token.is_none());
        assert_eq!(session.phase, ConnectionPhase::StaleToken);
    }

    fn chat_summary(index: usize) -> ChatSummary {
        ChatSummary {
            id: format!("chat-{index}"),
            title: format!("Chat {index}"),
            model_id: "model".into(),
            task_id: "llm_chat".into(),
            system_prompt: String::new(),
            settings: ChatSettings::default(),
            created_at: index as u64,
            updated_at: index as u64,
            pinned: false,
            last_message_preview: String::new(),
            message_count: 0,
        }
    }

    fn chat_page(chats: &[ChatSummary], offset: usize) -> ChatListResponse {
        let end = (offset + CHAT_PAGE_SIZE).min(chats.len());
        ChatListResponse {
            chats: chats[offset..end].to_vec(),
            total: chats.len(),
            limit: CHAT_PAGE_SIZE,
            offset,
            has_more: end < chats.len(),
        }
    }

    fn edited_phone_record(chat: &ChatSummary, patch: UpdateChatRequest) -> ChatRecord {
        ChatRecord {
            id: chat.id.clone(),
            title: patch.title.unwrap_or_else(|| chat.title.clone()),
            model_id: chat.model_id.clone(),
            task_id: chat.task_id.clone(),
            system_prompt: chat.system_prompt.clone(),
            settings: chat.settings.clone(),
            created_at: chat.created_at,
            updated_at: chat.updated_at + 1,
            pinned: patch.pinned.unwrap_or(chat.pinned),
        }
    }

    #[tokio::test]
    async fn offline_edits_survive_restart_and_failure_then_replay_without_duplicates() {
        let dir = std::env::temp_dir().join(format!(
            "edgelink-offline-edit-{:016x}",
            rand::random::<u64>()
        ));
        let cache = ChatHistoryCache::load(dir.clone());
        let mut phone = vec![chat_summary(1)];
        let id = phone[0].id.clone();
        let empty = HashSet::new();
        cache
            .apply_phone_list(phone.clone(), &empty, &empty)
            .unwrap();

        // A cache saved before any offline edit has no pending metadata in its JSON.
        let cache = ChatHistoryCache::load(dir.clone());
        for title in ["Draft name", "Final name", "Final name"] {
            cache
                .patch_local(
                    &id,
                    &UpdateChatRequest {
                        title: Some(title.into()),
                        pinned: None,
                    },
                )
                .unwrap()
                .unwrap();
        }
        cache
            .patch_local(
                &id,
                &UpdateChatRequest {
                    title: None,
                    pinned: Some(true),
                },
            )
            .unwrap()
            .unwrap();

        let cache = ChatHistoryCache::load(dir.clone());
        let detail = cache.get_detail(&id).unwrap();
        assert_eq!(detail.chat.title, "Final name");
        assert!(detail.chat.pinned);
        assert_eq!(cache.search_local("Final name").len(), 1);
        let mut attempts = 0;
        replay_chat_edits(&mut phone, &cache.pending_edits(), |chat_id, patch| {
            attempts += 1;
            assert_eq!(chat_id, id);
            assert_eq!(patch.title.as_deref(), Some("Final name"));
            assert_eq!(patch.pinned, Some(true));
            ready(Err("Phone unavailable".into()))
        })
        .await;
        let visible = cache
            .apply_phone_list(phone.clone(), &empty, &empty)
            .unwrap();
        assert_eq!(visible[0].title, "Final name");
        assert!(visible[0].pinned);
        let local_match = cache.merge_phone_search(vec![], "Final name");
        assert_eq!(local_match[0].id, id);
        let remote_match = cache.merge_phone_search(phone.clone(), "Final name");
        assert_eq!(remote_match.len(), 1);
        assert_eq!(remote_match[0].title, "Final name");
        assert!(remote_match[0].pinned);
        assert_eq!(attempts, 1);

        let cache = ChatHistoryCache::load(dir.clone());
        let original = phone[0].clone();
        replay_chat_edits(&mut phone, &cache.pending_edits(), |_, patch| {
            attempts += 1;
            ready(Ok(edited_phone_record(&original, patch)))
        })
        .await;
        assert_eq!(phone[0].title, "Final name");
        assert!(phone[0].pinned);

        // Simulate a restart before the successful PATCH was acknowledged locally.
        let cache = ChatHistoryCache::load(dir.clone());
        assert!(cache.pending_edits().contains_key(&id));
        replay_chat_edits(
            &mut phone,
            &cache.pending_edits(),
            |_, _| -> std::future::Ready<Result<ChatRecord, String>> {
                panic!("an edit already present on the phone must not be sent again")
            },
        )
        .await;
        cache.apply_phone_list(phone, &empty, &empty).unwrap();
        assert_eq!(attempts, 2);
        assert!(ChatHistoryCache::load(dir.clone())
            .pending_edits()
            .is_empty());
        fs::remove_dir_all(dir).unwrap();
    }

    #[tokio::test]
    async fn conflicting_phone_rename_is_preserved_while_nonconflicting_pin_syncs() {
        let dir = std::env::temp_dir().join(format!(
            "edgelink-offline-edit-conflict-{:016x}",
            rand::random::<u64>()
        ));
        let cache = ChatHistoryCache::load(dir.clone());
        let mut phone = vec![chat_summary(1)];
        let id = phone[0].id.clone();
        let empty = HashSet::new();
        cache
            .apply_phone_list(phone.clone(), &empty, &empty)
            .unwrap();
        cache
            .patch_local(
                &id,
                &UpdateChatRequest {
                    title: Some("Desktop name".into()),
                    pinned: Some(true),
                },
            )
            .unwrap()
            .unwrap();
        phone[0].title = "Phone name".into();
        phone[0].updated_at += 1;

        let remote = phone[0].clone();
        let mut attempts = 0;
        replay_chat_edits(&mut phone, &cache.pending_edits(), |_, patch| {
            attempts += 1;
            assert_eq!(patch.title, None);
            assert_eq!(patch.pinned, Some(true));
            ready(Ok(edited_phone_record(&remote, patch)))
        })
        .await;
        assert_eq!(attempts, 1);
        assert_eq!(phone[0].title, "Phone name");
        assert!(phone[0].pinned);
        let visible = cache
            .apply_phone_list(phone.clone(), &empty, &empty)
            .unwrap();
        assert_eq!(visible[0].title, "Desktop name");
        let cache = ChatHistoryCache::load(dir.clone());
        let pending = cache.pending_edits();
        let remaining = &pending[&id];
        assert_eq!(remaining.patch_for(&phone[0]).title, None);
        let original = chat_summary(1);
        assert_eq!(
            remaining.patch_for(&original).title.as_deref(),
            Some("Desktop name")
        );
        assert_eq!(remaining.patch_for(&original).pinned, None);

        // A later explicit online edit supersedes the pending rename.
        let request = UpdateChatRequest {
            title: Some("Confirmed name".into()),
            pinned: None,
        };
        let confirmed = cache
            .confirm_remote_edit(edited_phone_record(&phone[0], request.clone()), &request)
            .unwrap();
        assert_eq!(confirmed.title, "Confirmed name");
        assert!(ChatHistoryCache::load(dir.clone())
            .pending_edits()
            .is_empty());
        fs::remove_dir_all(dir).unwrap();
    }

    #[tokio::test]
    async fn interrupted_history_sync_keeps_cache_until_all_pages_arrive() {
        let dir = std::env::temp_dir().join(format!(
            "edgelink-chat-pagination-{:016x}",
            rand::random::<u64>()
        ));
        let cache = ChatHistoryCache::load(dir.clone());
        let previous: Vec<_> = (0..255).rev().map(chat_summary).collect();
        cache
            .apply_phone_list(previous.clone(), &HashSet::new(), &HashSet::new())
            .unwrap();
        cache.remove_chat("chat-2", true);
        cache.upsert_chat_start(
            "chat-255",
            "model",
            "llm_chat",
            "",
            ChatSettings::default(),
            "Local chat",
        );
        let cache_file = dir.join("chat_history_cache.json");
        let before = fs::read(&cache_file).unwrap();

        let phone: Vec<_> = std::iter::once(chat_summary(255))
            .chain(
                previous
                    .into_iter()
                    .filter(|chat| chat.id != "chat-1" && chat.id != "chat-2"),
            )
            .collect();
        let synced_deletions = HashSet::from(["chat-2".to_owned()]);
        let synced_uploads = HashSet::from(["chat-255".to_owned()]);
        let mut offsets = Vec::new();
        let interrupted = fetch_all_chat_pages(|offset| {
            offsets.push(offset);
            ready(if offset == 0 {
                Ok(chat_page(&phone, offset))
            } else {
                Err("USB disconnected".to_string())
            })
        })
        .await
        .and_then(|chats| cache.apply_phone_list(chats, &synced_deletions, &synced_uploads));
        assert_eq!(interrupted.unwrap_err(), "USB disconnected");
        assert_eq!(offsets, [0, 200]);
        assert_eq!(fs::read(&cache_file).unwrap(), before);
        assert_eq!(cache.list_summaries().len(), 255);
        assert!(cache.get_detail("chat-1").is_some());
        assert_eq!(cache.pending_deletions(), ["chat-2"]);
        assert_eq!(cache.unsynced_details()[0].chat.id, "chat-255");

        offsets.clear();
        let chats = fetch_all_chat_pages(|offset| {
            offsets.push(offset);
            ready(Ok(chat_page(&phone, offset)))
        })
        .await
        .unwrap();
        let merged = cache
            .apply_phone_list(chats, &synced_deletions, &synced_uploads)
            .unwrap();
        assert_eq!(offsets, [0, 200]);
        assert_eq!(merged.len(), 254);
        let reloaded = ChatHistoryCache::load(dir.clone());
        assert!(reloaded.get_detail("chat-0").is_some());
        assert!(reloaded.get_detail("chat-1").is_none());
        assert!(reloaded.get_detail("chat-2").is_none());
        assert!(reloaded.pending_deletions().is_empty());
        assert!(reloaded.unsynced_details().is_empty());
        fs::remove_dir_all(dir).unwrap();
    }

    #[tokio::test]
    async fn overlapping_history_pages_are_rejected() {
        let phone: Vec<_> = (0..255).map(chat_summary).collect();
        let result = fetch_all_chat_pages(|offset| {
            let mut page = chat_page(&phone, offset);
            if offset > 0 {
                page.chats[0] = phone[offset - 1].clone();
            }
            ready(Ok(page))
        })
        .await;
        assert!(result.is_err());
    }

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
