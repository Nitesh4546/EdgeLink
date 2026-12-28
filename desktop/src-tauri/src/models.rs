use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ConnectionRequest {
    pub device_id: String,
    pub device_name: String,
    pub model: String,
    pub manufacturer: String,
    pub android_version: String,
    pub sdk_int: i32,
    pub app_version: String,
    pub pairing_code: String,
    pub free_ram_mb: i64,
    pub total_ram_mb: i64,
    pub battery_percent: i32,
    pub battery_temp_c: f32,
    pub thermal_status: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ConnectionResponse {
    pub allowed: bool,
    pub token: Option<String>,
    pub message: Option<String>,
}

#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct HandshakeBye {
    #[serde(rename = "type")]
    pub msg_type: String,
    pub device_id: Option<String>,
    pub reason: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct TaskSummaryDto {
    pub id: String,
    pub label: String,
    pub short_description: String,
    pub description: String,
    pub supported: bool,
    pub unsupported_reason: Option<String>,
    pub model_count: i32,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct DeviceStatusResponse {
    pub device_id: String,
    pub device_name: String,
    pub model: String,
    pub android_version: String,
    pub app_version: String,
    pub usb_connected: bool,
    pub paired: bool,
    pub loaded_model: Option<String>,
    pub loaded_model_task_id: Option<String>,
    pub free_ram_mb: i64,
    pub avail_mem_mb: i64,
    pub total_ram_mb: i64,
    pub low_memory: bool,
    pub battery_percent: i32,
    pub battery_temp_c: f32,
    #[serde(default)]
    pub battery_optimized: bool,
    pub thermal_status: String,
    pub thermal_status_code: i32,
    pub thermal_headroom: Option<f32>,
    pub default_backend: String,
    pub recommended_max_tokens: i32,
    #[serde(default = "default_max_tokens_min")]
    pub max_tokens_min: i32,
    #[serde(default = "default_max_tokens_max")]
    pub max_tokens_max: i32,
    pub allowlist_source: String,
    pub supported_tasks: Vec<String>,
    pub unsupported_tasks: Vec<TaskSummaryDto>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ApiErrorResponse {
    pub error: String,
    pub message: String,
    #[serde(default)]
    pub preflight: Option<LoadPreflightDto>,
    #[serde(default)]
    pub can_force: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct TasksResponse {
    pub allowlist_source: String,
    pub tasks: Vec<TaskSummaryDto>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ModelDownloadStatusDto {
    pub status: String,
    pub received_bytes: u64,
    pub total_bytes: u64,
    pub bytes_per_second: u64,
    pub remaining_ms: u64,
    pub progress_percent: f32,
    pub error_message: Option<String>,
    pub auth_error: Option<String>,
    pub failure_reason: Option<String>,
    pub updated_at_ms: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ServerModelDto {
    pub name: String,
    pub normalized_name: String,
    pub model_id: String,
    pub display_name: String,
    pub description: String,
    pub size_in_bytes: u64,
    pub total_bytes: u64,
    pub min_device_memory_in_gb: Option<i32>,
    pub recommended_for_device: bool,
    pub task_ids: Vec<String>,
    pub best_for_task_ids: Vec<String>,
    pub supports_image: bool,
    pub supports_audio: bool,
    pub is_zip: bool,
    pub recommended_max_tokens: i32,
    pub default_backend: String,
    pub download_url: String,
    pub download_file_name: String,
    pub version: String,
    pub loaded: bool,
    pub download_status: ModelDownloadStatusDto,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ModelsResponse {
    pub allowlist_source: String,
    pub free_storage_mb: Option<i64>,
    pub hf_token_configured: bool,
    pub loaded_model: Option<String>,
    pub models: Vec<ServerModelDto>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct HfTokenStatusResponse {
    pub configured: bool,
    pub message: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SetHfTokenRequest {
    pub token: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct StartDownloadRequest {
    pub task_id: Option<String>,
    pub include_extra_data_files: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DownloadActionResponse {
    pub model_name: String,
    pub accepted: bool,
    pub status: ModelDownloadStatusDto,
    pub message: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DeleteModelResponse {
    pub model_name: String,
    pub deleted: bool,
    pub status: ModelDownloadStatusDto,
    pub message: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DownloadProgressEvent {
    pub model_name: String,
    pub normalized_name: String,
    pub download_status: ModelDownloadStatusDto,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DownloadSnapshotEvent {
    pub models: Vec<DownloadProgressEvent>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct LoadPreflightDto {
    pub can_load: bool,
    pub avail_mem_mb: i64,
    pub total_mem_mb: i64,
    pub estimated_required_mb: i64,
    pub low_memory: bool,
    pub thermal_status: String,
    pub thermal_status_code: i32,
    pub thermal_headroom: Option<f32>,
    pub warning: Option<String>,
    pub reason: Option<String>,
    #[serde(default)]
    pub model_file_size_mb: Option<i64>,
    #[serde(default)]
    pub model_weights_estimate_mb: Option<i64>,
    #[serde(default)]
    pub kv_cache_estimate_mb: Option<i64>,
    #[serde(default)]
    pub runtime_overhead_mb: Option<i64>,
    #[serde(default)]
    pub android_reserve_mb: Option<i64>,
    #[serde(default)]
    pub usable_avail_mb: Option<i64>,
    #[serde(default)]
    pub estimate_max_tokens: Option<i32>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ModelRuntimeResponse {
    pub state: String,
    pub model_name: Option<String>,
    pub task_id: Option<String>,
    pub backend: Option<String>,
    pub max_tokens: Option<i32>,
    pub load_duration_ms: Option<u64>,
    pub support_image: bool,
    pub support_audio: bool,
    pub preflight: LoadPreflightDto,
    pub last_error: Option<String>,
    pub updated_at_ms: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct LoadModelRequest {
    pub task_id: Option<String>,
    pub force_unload_existing: bool,
    pub max_tokens: Option<i32>,
    pub force: bool,
}

fn default_max_tokens_min() -> i32 {
    128
}

fn default_max_tokens_max() -> i32 {
    2048
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct LoadModelResponse {
    pub loaded: bool,
    pub runtime: ModelRuntimeResponse,
    pub message: Option<String>,
    #[serde(default)]
    pub warning: Option<String>,
    #[serde(default)]
    pub warnings: Vec<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct UnloadModelResponse {
    pub unloaded: bool,
    pub previous_model_name: Option<String>,
    pub runtime: ModelRuntimeResponse,
    pub message: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ChatRequest {
    pub prompt: String,
    pub chat_id: Option<String>,
    pub task_id: Option<String>,
    pub system_instruction: Option<String>,
    pub temperature: Option<f32>,
    pub top_k: Option<i32>,
    pub top_p: Option<f32>,
    pub max_tokens: Option<i32>,
    pub enable_thinking: bool,
    pub reset_conversation: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ResetConversationRequest {
    pub task_id: Option<String>,
    pub system_instruction: Option<String>,
    pub temperature: Option<f32>,
    pub top_k: Option<i32>,
    pub top_p: Option<f32>,
    pub max_tokens: Option<i32>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ChatStreamStartDto {
    #[serde(default)]
    pub chat_id: String,
    pub model_name: String,
    pub task_id: String,
    pub max_tokens: i32,
    pub temperature: f32,
    pub top_k: i32,
    pub top_p: f32,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ChatStreamTokenDto {
    pub token: String,
    pub thinking: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ChatStreamDoneDto {
    #[serde(default)]
    pub chat_id: String,
    pub final_response: String,
    pub thinking: Option<String>,
    pub duration_ms: u64,
    pub ttft_ms: Option<u64>,
    pub chunk_count: i32,
    pub cancelled: bool,
    pub avail_mem_mb: i64,
    pub thermal_status: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ChatSettings {
    #[serde(default = "default_temp")]
    pub temperature: f32,
    #[serde(default = "default_top_k")]
    pub top_k: i32,
    #[serde(default = "default_top_p")]
    pub top_p: f32,
    #[serde(default = "default_max_tokens")]
    pub max_tokens: i32,
}

fn default_temp() -> f32 {
    0.8
}
fn default_top_k() -> i32 {
    40
}
fn default_top_p() -> f32 {
    0.95
}
fn default_max_tokens() -> i32 {
    1024
}

impl Default for ChatSettings {
    fn default() -> Self {
        Self {
            temperature: default_temp(),
            top_k: default_top_k(),
            top_p: default_top_p(),
            max_tokens: default_max_tokens(),
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct ChatRecord {
    pub id: String,
    pub title: String,
    pub model_id: String,
    pub task_id: String,
    #[serde(default)]
    pub system_prompt: String,
    #[serde(default)]
    pub settings: ChatSettings,
    pub created_at: u64,
    pub updated_at: u64,
    #[serde(default)]
    pub pinned: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ChatSummary {
    pub id: String,
    pub title: String,
    pub model_id: String,
    pub task_id: String,
    #[serde(default)]
    pub system_prompt: String,
    #[serde(default)]
    pub settings: ChatSettings,
    pub created_at: u64,
    pub updated_at: u64,
    #[serde(default)]
    pub pinned: bool,
    #[serde(default)]
    pub last_message_preview: String,
    #[serde(default)]
    pub message_count: usize,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ChatMessageRecord {
    pub id: String,
    pub chat_id: String,
    pub role: String,
    pub content: String,
    #[serde(default)]
    pub thinking: Option<String>,
    #[serde(default)]
    pub stopped: bool,
    pub created_at: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ChatListResponse {
    pub chats: Vec<ChatSummary>,
    pub total: usize,
    pub limit: usize,
    pub offset: usize,
    pub has_more: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ChatDetailResponse {
    pub chat: ChatRecord,
    pub messages: Vec<ChatMessageRecord>,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CreateChatRequest {
    #[serde(skip_serializing_if = "Option::is_none")]
    pub id: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub title: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub model_id: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub task_id: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub system_prompt: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub settings: Option<ChatSettings>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub pinned: Option<bool>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub created_at: Option<u64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub updated_at: Option<u64>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub messages: Vec<ChatMessageRecord>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct UpdateChatRequest {
    #[serde(skip_serializing_if = "Option::is_none")]
    pub title: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub pinned: Option<bool>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DeleteChatResponse {
    pub id: String,
    pub deleted: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ClearChatsResponse {
    pub deleted_count: usize,
    pub cleared: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct StopChatResponse {
    pub stopped: bool,
    pub message: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ResetConversationResponse {
    pub reset: bool,
    pub model_name: Option<String>,
    pub task_id: Option<String>,
    pub message: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct StartChatStreamAck {
    pub stream_id: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", tag = "kind")]
pub enum ChatStreamUiEvent {
    Start {
        #[serde(rename = "streamId")]
        stream_id: String,
        info: ChatStreamStartDto,
    },
    Token {
        #[serde(rename = "streamId")]
        stream_id: String,
        token: String,
        thinking: Option<String>,
    },
    Done {
        #[serde(rename = "streamId")]
        stream_id: String,
        info: ChatStreamDoneDto,
    },
    Error {
        #[serde(rename = "streamId")]
        stream_id: String,
        error: String,
        message: String,
    },
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AdbStatus {
    pub installed: bool,
    pub version: Option<String>,
    pub error: Option<String>,
    pub install_hint: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct UsbDeviceInfo {
    pub serial: String,
    pub state: String,
    pub model: Option<String>,
    pub product: Option<String>,
    pub tunnels_active: bool,
    pub tunnel_error: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PendingPairingRequest {
    pub request_id: String,
    pub request: ConnectionRequest,
    pub received_at_ms: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct TrustedDevice {
    pub device_id: String,
    pub device_name: String,
    pub model: String,
    pub added_at_ms: u64,
}

#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub enum ConnectionPhase {
    AdbMissing,
    WaitingForDevice,
    WaitingForHandshake,
    AwaitingApproval,
    Connected,
    StaleToken,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ConnectionSnapshot {
    pub adb: AdbStatus,
    pub usb_device: Option<UsbDeviceInfo>,
    pub phase: ConnectionPhase,
    pub pending_pairing: Option<PendingPairingRequest>,
    pub connected_device: Option<ConnectionRequest>,
    pub last_status: Option<DeviceStatusResponse>,
    pub trusted_devices: Vec<TrustedDevice>,
    pub last_error: Option<String>,
    pub handshake_bind_addr: String,
}
