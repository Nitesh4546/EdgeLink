mod adb;
mod api_client;
mod chat;
mod chat_history;
mod handshake;
mod models;
mod sse;
mod state;
mod trust_store;

use crate::adb::{refresh_usb_state, spawn_adb_watcher};
use crate::api_client::{
    cancel_model_download_internal, clear_all_chats_internal, clear_hf_token_internal,
    create_chat_internal, delete_chat_internal, delete_model_internal, fetch_models_internal,
    fetch_runtime_state_internal, fetch_tasks_internal, get_chat_detail_internal,
    get_hf_token_status_internal, get_model_download_status_internal, load_model_internal,
    refresh_status_internal, search_chats_internal, set_hf_token_internal, spawn_health_probe,
    start_model_download_internal, sync_chats_internal, unload_model_internal,
    update_chat_internal,
};
use crate::chat::{reset_chat_internal, start_chat_stream_internal, stop_chat_internal};
use crate::handshake::{spawn_handshake_listener, submit_pairing_decision};
use crate::models::{
    ChatDetailResponse, ChatRecord, ChatRequest, ChatSummary, ConnectionPhase, ConnectionSnapshot,
    CreateChatRequest, DeleteModelResponse, DeviceStatusResponse, DownloadActionResponse,
    HfTokenStatusResponse, LoadModelResponse, ModelDownloadStatusDto, ModelRuntimeResponse,
    ModelsResponse, ResetConversationRequest, ResetConversationResponse, StartChatStreamAck,
    StopChatResponse, TasksResponse, TrustedDevice, UnloadModelResponse, UpdateChatRequest,
};
use crate::sse::spawn_download_sse_listener;
use crate::state::SharedState;
use std::sync::Arc;
use tauri::{AppHandle, Manager, State};

#[tauri::command]
async fn get_connection_state(state: State<'_, Arc<SharedState>>) -> Result<ConnectionSnapshot, String> {
    Ok(state.snapshot().await)
}

#[tauri::command]
async fn refresh_adb(
    state: State<'_, Arc<SharedState>>,
    app: AppHandle,
) -> Result<ConnectionSnapshot, String> {
    refresh_usb_state(&state, &app).await;
    Ok(state.snapshot().await)
}

#[tauri::command]
async fn respond_to_pairing(
    request_id: String,
    allow: bool,
    always_allow: bool,
    state: State<'_, Arc<SharedState>>,
    app: AppHandle,
) -> Result<ConnectionSnapshot, String> {
    submit_pairing_decision(&state, &app, request_id, allow, always_allow).await?;
    Ok(state.snapshot().await)
}

#[tauri::command]
async fn fetch_device_status(
    state: State<'_, Arc<SharedState>>,
    app: AppHandle,
) -> Result<DeviceStatusResponse, String> {
    refresh_status_internal(&state, &app).await
}

#[tauri::command]
async fn fetch_tasks(
    refresh: Option<bool>,
    state: State<'_, Arc<SharedState>>,
    app: AppHandle,
) -> Result<TasksResponse, String> {
    fetch_tasks_internal(&state, &app, refresh.unwrap_or(false)).await
}

#[tauri::command]
async fn fetch_models(
    refresh: Option<bool>,
    state: State<'_, Arc<SharedState>>,
    app: AppHandle,
) -> Result<ModelsResponse, String> {
    fetch_models_internal(&state, &app, refresh.unwrap_or(false)).await
}

#[tauri::command]
async fn get_hf_token_status(
    state: State<'_, Arc<SharedState>>,
    app: AppHandle,
) -> Result<HfTokenStatusResponse, String> {
    get_hf_token_status_internal(&state, &app).await
}

#[tauri::command]
async fn set_hf_token(
    token: String,
    state: State<'_, Arc<SharedState>>,
    app: AppHandle,
) -> Result<HfTokenStatusResponse, String> {
    set_hf_token_internal(&state, &app, token).await
}

#[tauri::command]
async fn clear_hf_token(
    state: State<'_, Arc<SharedState>>,
    app: AppHandle,
) -> Result<HfTokenStatusResponse, String> {
    clear_hf_token_internal(&state, &app).await
}

#[tauri::command]
async fn get_model_download_status(
    model_name: String,
    state: State<'_, Arc<SharedState>>,
    app: AppHandle,
) -> Result<ModelDownloadStatusDto, String> {
    get_model_download_status_internal(&state, &app, &model_name).await
}

#[tauri::command]
async fn start_model_download(
    model_name: String,
    task_id: Option<String>,
    state: State<'_, Arc<SharedState>>,
    app: AppHandle,
) -> Result<DownloadActionResponse, String> {
    start_model_download_internal(&state, &app, &model_name, task_id).await
}

#[tauri::command]
async fn cancel_model_download(
    model_name: String,
    state: State<'_, Arc<SharedState>>,
    app: AppHandle,
) -> Result<DownloadActionResponse, String> {
    cancel_model_download_internal(&state, &app, &model_name).await
}

#[tauri::command]
async fn delete_downloaded_model(
    model_name: String,
    state: State<'_, Arc<SharedState>>,
    app: AppHandle,
) -> Result<DeleteModelResponse, String> {
    delete_model_internal(&state, &app, &model_name).await
}

#[tauri::command]
async fn fetch_runtime_state(
    state: State<'_, Arc<SharedState>>,
    app: AppHandle,
) -> Result<ModelRuntimeResponse, String> {
    fetch_runtime_state_internal(&state, &app).await
}

#[tauri::command]
async fn load_model(
    model_name: String,
    task_id: Option<String>,
    force_unload_existing: Option<bool>,
    max_tokens: Option<i32>,
    force: Option<bool>,
    state: State<'_, Arc<SharedState>>,
    app: AppHandle,
) -> Result<LoadModelResponse, String> {
    load_model_internal(
        &state,
        &app,
        &model_name,
        task_id,
        force_unload_existing.unwrap_or(true),
        max_tokens,
        force.unwrap_or(false),
    )
    .await
}

#[tauri::command]
fn open_external_url(url: String) -> Result<(), String> {
    let trimmed = url.trim();
    if (!trimmed.starts_with("https://") && !trimmed.starts_with("http://"))
        || trimmed.chars().any(|c| c.is_control() || c.is_whitespace())
    {
        return Err("Only valid http:// or https:// URLs can be opened".to_string());
    }
    #[cfg(target_os = "linux")]
    let status = std::process::Command::new("xdg-open").arg(trimmed).status();
    #[cfg(target_os = "macos")]
    let status = std::process::Command::new("open").arg(trimmed).status();
    #[cfg(target_os = "windows")]
    let status = std::process::Command::new("cmd")
        .args(["/C", "start", "", trimmed])
        .status();

    match status {
        Ok(s) if s.success() => Ok(()),
        Ok(s) => Err(format!("Browser launcher exited with status {s}")),
        Err(e) => Err(format!("Failed to open browser: {e}")),
    }
}

#[tauri::command]
async fn unload_model(
    state: State<'_, Arc<SharedState>>,
    app: AppHandle,
) -> Result<UnloadModelResponse, String> {
    unload_model_internal(&state, &app).await
}

#[tauri::command]
async fn disconnect_device(
    state: State<'_, Arc<SharedState>>,
    app: AppHandle,
) -> Result<ConnectionSnapshot, String> {
    let snapshot = {
        let mut guard = state.inner.lock().await;
        guard.session_token = None;
        guard.connected_device = None;
        guard.last_status = None;
        guard.last_error = Some(
            "Disconnected on desktop. Click Refresh ADB or tap Re-pair on the phone to reconnect."
                .to_string(),
        );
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
        state.notify_session_token(None);
        state.build_snapshot(&guard)
    };
    state.emit_snapshot(&app, &snapshot);
    Ok(snapshot)
}

#[tauri::command]
async fn start_chat_stream(
    stream_id: Option<String>,
    request: ChatRequest,
    state: State<'_, Arc<SharedState>>,
    app: AppHandle,
) -> Result<StartChatStreamAck, String> {
    start_chat_stream_internal(&state, &app, stream_id, request).await
}

#[tauri::command]
async fn stop_chat(
    state: State<'_, Arc<SharedState>>,
    app: AppHandle,
) -> Result<StopChatResponse, String> {
    stop_chat_internal(&state, &app).await
}

#[tauri::command]
async fn reset_chat(
    request: Option<ResetConversationRequest>,
    state: State<'_, Arc<SharedState>>,
    app: AppHandle,
) -> Result<ResetConversationResponse, String> {
    reset_chat_internal(
        &state,
        &app,
        request.unwrap_or(ResetConversationRequest {
            task_id: None,
            system_instruction: None,
            temperature: None,
            top_k: None,
            top_p: None,
            max_tokens: None,
        }),
    )
    .await
}

#[tauri::command]
async fn get_cached_chats(state: State<'_, Arc<SharedState>>) -> Result<Vec<ChatSummary>, String> {
    Ok(state.chat_history.list_summaries())
}

#[tauri::command]
async fn sync_chats(
    state: State<'_, Arc<SharedState>>,
    app: AppHandle,
) -> Result<Vec<ChatSummary>, String> {
    sync_chats_internal(&state, &app).await
}

#[tauri::command]
async fn search_chats(
    query: String,
    state: State<'_, Arc<SharedState>>,
    app: AppHandle,
) -> Result<Vec<ChatSummary>, String> {
    search_chats_internal(&state, &app, &query).await
}

#[tauri::command]
async fn get_chat_detail(
    chat_id: String,
    state: State<'_, Arc<SharedState>>,
    app: AppHandle,
) -> Result<ChatDetailResponse, String> {
    get_chat_detail_internal(&state, &app, &chat_id).await
}

#[tauri::command]
async fn create_chat(
    request: Option<CreateChatRequest>,
    state: State<'_, Arc<SharedState>>,
    app: AppHandle,
) -> Result<ChatDetailResponse, String> {
    create_chat_internal(
        &state,
        &app,
        request.unwrap_or_default(),
    )
    .await
}

#[tauri::command]
async fn update_chat(
    chat_id: String,
    request: UpdateChatRequest,
    state: State<'_, Arc<SharedState>>,
    app: AppHandle,
) -> Result<ChatRecord, String> {
    update_chat_internal(&state, &app, &chat_id, request).await
}

#[tauri::command]
async fn delete_chat(
    chat_id: String,
    state: State<'_, Arc<SharedState>>,
    app: AppHandle,
) -> Result<(), String> {
    delete_chat_internal(&state, &app, &chat_id).await
}

#[tauri::command]
async fn clear_all_chats(
    state: State<'_, Arc<SharedState>>,
    app: AppHandle,
) -> Result<(), String> {
    clear_all_chats_internal(&state, &app).await
}

#[tauri::command]
async fn list_trusted_devices(
    state: State<'_, Arc<SharedState>>,
) -> Result<Vec<TrustedDevice>, String> {
    Ok(state.trust_store.list())
}

#[tauri::command]
async fn forget_trusted_device(
    device_id: String,
    state: State<'_, Arc<SharedState>>,
    app: AppHandle,
) -> Result<ConnectionSnapshot, String> {
    state.trust_store.forget_device(&device_id)?;
    let snapshot = state.snapshot().await;
    state.emit_snapshot(&app, &snapshot);
    Ok(snapshot)
}

pub(crate) fn should_notify_when_inactive(is_focused: bool, is_minimized: bool) -> bool {
    !is_focused || is_minimized
}

#[tauri::command]
async fn notify_response_ready(
    window: tauri::Window,
    title: String,
    body: String,
) -> Result<bool, String> {
    let is_focused = window.is_focused().unwrap_or(false);
    let is_minimized = window.is_minimized().unwrap_or(false);
    if !should_notify_when_inactive(is_focused, is_minimized) {
        return Ok(false);
    }

    #[cfg(target_os = "linux")]
    {
        let clean_title = if title.trim().is_empty() {
            "Response ready".to_string()
        } else {
            title.trim().to_string()
        };
        let clean_body = body.trim().to_string();
        let icon_arg = window
            .app_handle()
            .path()
            .app_data_dir()
            .ok()
            .and_then(|dir| {
                let icon_path = dir.join("edgelink-notification-icon.png");
                if !icon_path.exists() {
                    let _ = std::fs::create_dir_all(&dir);
                    std::fs::write(&icon_path, include_bytes!("../icons/128x128.png")).ok()?;
                }
                icon_path.to_str().map(|s| s.to_string())
            })
            .unwrap_or_else(|| "dialog-information".to_string());
        let sent = tokio::task::spawn_blocking(move || {
            let mut cmd = std::process::Command::new("notify-send");
            cmd.args([
                "-a",
                "EdgeLink",
                "-i",
                &icon_arg,
                &clean_title,
            ]);
            if !clean_body.is_empty() {
                cmd.arg(&clean_body);
            }
            cmd.status().map(|s| s.success()).unwrap_or(false)
        })
        .await
        .unwrap_or(false);
        Ok(sent)
    }
    #[cfg(not(target_os = "linux"))]
    {
        Ok(false)
    }
}

fn migrate_legacy_dir_file(target_dir: &std::path::Path, file_name: &str) {
    let target_file = target_dir.join(file_name);
    if target_file.exists() {
        return;
    }
    let Some(parent) = target_dir.parent() else {
        return;
    };
    let legacy_file = parent
        .join("com.google.aiedge.gallery.desktop")
        .join(file_name);
    if legacy_file.exists() {
        if let Err(err) = std::fs::create_dir_all(target_dir) {
            eprintln!("EdgeLink: failed creating dir {}: {err}", target_dir.display());
            return;
        }
        if let Err(err) = std::fs::copy(&legacy_file, &target_file) {
            eprintln!(
                "EdgeLink: failed migrating {} -> {}: {err}",
                legacy_file.display(),
                target_file.display()
            );
        }
    }
}

#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    tauri::Builder::default()
        .setup(|app| {
            let config_dir = app
                .path()
                .app_config_dir()
                .map_err(|e| format!("Failed to resolve app config dir: {e}"))?;
            let data_dir = app
                .path()
                .app_data_dir()
                .unwrap_or_else(|_| config_dir.clone());
            migrate_legacy_dir_file(&config_dir, "trusted_devices.json");
            migrate_legacy_dir_file(&data_dir, "chat_history_cache.json");
            let shared_state = Arc::new(SharedState::new(config_dir, data_dir));
            app.manage(Arc::clone(&shared_state));

            let handle = app.handle().clone();
            spawn_handshake_listener(Arc::clone(&shared_state), handle.clone());
            spawn_download_sse_listener(Arc::clone(&shared_state), handle.clone());
            spawn_health_probe(Arc::clone(&shared_state), handle.clone());
            spawn_adb_watcher(shared_state, handle);
            Ok(())
        })
        .invoke_handler(tauri::generate_handler![
            get_connection_state,
            refresh_adb,
            respond_to_pairing,
            fetch_device_status,
            fetch_tasks,
            fetch_models,
            get_hf_token_status,
            set_hf_token,
            clear_hf_token,
            get_model_download_status,
            start_model_download,
            cancel_model_download,
            delete_downloaded_model,
            fetch_runtime_state,
            load_model,
            unload_model,
            open_external_url,
            start_chat_stream,
            stop_chat,
            reset_chat,
            get_cached_chats,
            sync_chats,
            search_chats,
            get_chat_detail,
            create_chat,
            update_chat,
            delete_chat,
            clear_all_chats,
            disconnect_device,
            list_trusted_devices,
            forget_trusted_device,
            notify_response_ready,
        ])
        .build(tauri::generate_context!())
        .expect("error while building EdgeLink")
        .run(|app_handle, event| {
            if let tauri::RunEvent::Exit = event {
                if let Some(state) = app_handle.try_state::<Arc<SharedState>>() {
                    state.request_shutdown();
                }
            }
        });
}
