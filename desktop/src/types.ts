export interface ConnectionRequest {
  deviceId: string;
  deviceName: string;
  model: string;
  manufacturer: string;
  androidVersion: string;
  sdkInt: number;
  appVersion: string;
  pairingCode: string;
  freeRamMb: number;
  totalRamMb: number;
  batteryPercent: number;
  batteryTempC: number;
  thermalStatus: string;
}

export interface TaskSummaryDto {
  id: string;
  label: string;
  shortDescription: string;
  description: string;
  supported: boolean;
  unsupportedReason?: string | null;
  modelCount: number;
}

export interface DeviceStatusResponse {
  deviceId: string;
  deviceName: string;
  model: string;
  androidVersion: string;
  appVersion: string;
  usbConnected: boolean;
  paired: boolean;
  loadedModel?: string | null;
  loadedModelTaskId?: string | null;
  freeRamMb: number;
  availMemMb: number;
  totalRamMb: number;
  lowMemory: boolean;
  batteryPercent: number;
  batteryTempC: number;
  batteryOptimized?: boolean;
  thermalStatus: string;
  thermalStatusCode: number;
  thermalHeadroom?: number | null;
  defaultBackend: string;
  recommendedMaxTokens: number;
  maxTokensMin?: number;
  maxTokensMax?: number;
  allowlistSource: string;
  supportedTasks: string[];
  unsupportedTasks: TaskSummaryDto[];
}

export interface AdbStatus {
  installed: boolean;
  version?: string | null;
  error?: string | null;
  installHint: string;
}

export interface UsbDeviceInfo {
  serial: string;
  state: string;
  model?: string | null;
  product?: string | null;
  tunnelsActive: boolean;
  tunnelError?: string | null;
}

export interface PendingPairingRequest {
  requestId: string;
  request: ConnectionRequest;
  receivedAtMs: number;
}

export interface TrustedDevice {
  deviceId: string;
  deviceName: string;
  model: string;
  addedAtMs: number;
}

export type ConnectionPhase =
  | "adb_missing"
  | "waiting_for_device"
  | "waiting_for_handshake"
  | "awaiting_approval"
  | "connected"
  | "stale_token";

export interface ConnectionSnapshot {
  adb: AdbStatus;
  usbDevice?: UsbDeviceInfo | null;
  phase: ConnectionPhase;
  pendingPairing?: PendingPairingRequest | null;
  connectedDevice?: ConnectionRequest | null;
  lastStatus?: DeviceStatusResponse | null;
  trustedDevices: TrustedDevice[];
  lastError?: string | null;
  handshakeBindAddr: string;
}

export interface TasksResponse {
  allowlistSource: string;
  tasks: TaskSummaryDto[];
}

export type ModelDownloadStatusType =
  | "NOT_DOWNLOADED"
  | "PARTIALLY_DOWNLOADED"
  | "IN_PROGRESS"
  | "UNZIPPING"
  | "SUCCEEDED"
  | "FAILED"
  | "UNAVAILABLE";

export interface ModelDownloadStatusDto {
  status: ModelDownloadStatusType | string;
  receivedBytes: number;
  totalBytes: number;
  bytesPerSecond: number;
  remainingMs: number;
  progressPercent: number;
  errorMessage?: string | null;
  authError?: string | null;
  failureReason?: string | null;
  updatedAtMs: number;
}

export interface ServerModelDto {
  name: string;
  normalizedName: string;
  modelId: string;
  displayName: string;
  description: string;
  sizeInBytes: number;
  totalBytes: number;
  minDeviceMemoryInGb?: number | null;
  recommendedForDevice: boolean;
  taskIds: string[];
  bestForTaskIds: string[];
  supportsImage: boolean;
  supportsAudio: boolean;
  isZip: boolean;
  recommendedMaxTokens: number;
  defaultBackend: string;
  downloadUrl: string;
  downloadFileName: string;
  version: string;
  loaded: boolean;
  downloadStatus: ModelDownloadStatusDto;
}

export interface ModelsResponse {
  allowlistSource: string;
  freeStorageMb?: number | null;
  hfTokenConfigured: boolean;
  loadedModel?: string | null;
  models: ServerModelDto[];
}

export interface HfTokenStatusResponse {
  configured: boolean;
  message?: string | null;
}

export interface DownloadActionResponse {
  modelName: string;
  accepted: boolean;
  status: ModelDownloadStatusDto;
  message?: string | null;
}

export interface DeleteModelResponse {
  modelName: string;
  deleted: boolean;
  status: ModelDownloadStatusDto;
  message?: string | null;
}

export interface DownloadProgressEvent {
  modelName: string;
  normalizedName: string;
  downloadStatus: ModelDownloadStatusDto;
}

export interface DownloadSnapshotEvent {
  models: DownloadProgressEvent[];
}

export interface LoadPreflightDto {
  canLoad: boolean;
  availMemMb: number;
  totalMemMb: number;
  estimatedRequiredMb: number;
  modelFileSizeMb?: number;
  modelWeightsEstimateMb?: number;
  kvCacheEstimateMb?: number;
  runtimeOverheadMb?: number;
  androidReserveMb?: number;
  usableAvailMb?: number;
  estimateMaxTokens?: number;
  lowMemory: boolean;
  thermalStatus: string;
  thermalStatusCode: number;
  thermalHeadroom?: number | null;
  warning?: string | null;
  reason?: string | null;
}

export interface ModelRuntimeResponse {
  state: "IDLE" | "LOADING" | "LOADED" | "UNLOADING" | "ERROR" | string;
  modelName?: string | null;
  taskId?: string | null;
  backend?: string | null;
  maxTokens?: number | null;
  loadDurationMs?: number | null;
  supportImage: boolean;
  supportAudio: boolean;
  preflight: LoadPreflightDto;
  lastError?: string | null;
  updatedAtMs: number;
}

export interface LoadModelResponse {
  loaded: boolean;
  runtime: ModelRuntimeResponse;
  warning?: string | null;
  warnings?: string[];
  message?: string | null;
}

export interface UnloadModelResponse {
  unloaded: boolean;
  previousModelName?: string | null;
  runtime: ModelRuntimeResponse;
  message?: string | null;
}

export interface ChatRequest {
  prompt: string;
  chatId?: string | null;
  taskId?: string | null;
  systemInstruction?: string | null;
  temperature?: number | null;
  topK?: number | null;
  topP?: number | null;
  maxTokens?: number | null;
  enableThinking: boolean;
  resetConversation: boolean;
}

export interface ResetConversationRequest {
  taskId?: string | null;
  systemInstruction?: string | null;
  temperature?: number | null;
  topK?: number | null;
  topP?: number | null;
  maxTokens?: number | null;
}

export interface ChatStreamStartDto {
  chatId?: string;
  modelName: string;
  taskId: string;
  maxTokens: number;
  temperature: number;
  topK: number;
  topP: number;
}

export interface ChatStreamDoneDto {
  chatId?: string;
  finalResponse: string;
  thinking?: string | null;
  durationMs: number;
  ttftMs?: number | null;
  chunkCount: number;
  cancelled: boolean;
  availMemMb: number;
  thermalStatus: string;
}

export interface ChatSettingsDto {
  temperature: number;
  topK: number;
  topP: number;
  maxTokens: number;
}

export interface ChatRecordDto {
  id: string;
  title: string;
  modelId: string;
  taskId: string;
  systemPrompt: string;
  settings: ChatSettingsDto;
  createdAt: number;
  updatedAt: number;
  pinned: boolean;
}

export interface ChatSummaryDto extends ChatRecordDto {
  lastMessagePreview: string;
  messageCount: number;
}

export interface ChatMessageRecordDto {
  id: string;
  chatId: string;
  role: "user" | "assistant" | string;
  content: string;
  thinking?: string | null;
  stopped: boolean;
  createdAt: number;
}

export interface ChatDetailResponse {
  chat: ChatRecordDto;
  messages: ChatMessageRecordDto[];
}

export interface StartChatStreamAck {
  streamId: string;
}

export interface StopChatResponse {
  stopped: boolean;
  message: string;
}

export interface ResetConversationResponse {
  reset: boolean;
  modelName?: string | null;
  taskId?: string | null;
  message: string;
}

export type ChatStreamUiEvent =
  | {
      kind: "start";
      streamId: string;
      info: ChatStreamStartDto;
    }
  | {
      kind: "token";
      streamId: string;
      token: string;
      thinking?: string | null;
    }
  | {
      kind: "done";
      streamId: string;
      info: ChatStreamDoneDto;
    }
  | {
      kind: "error";
      streamId: string;
      error: string;
      message: string;
    };
