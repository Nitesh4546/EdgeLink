import React, { useEffect, useMemo, useState } from "react";
import {
  ArrowLeft,
  Cpu,
  Download,
  ExternalLink,
  HardDrive,
  KeyRound,
  MessageSquare,
  Play,
  RefreshCw,
  RotateCcw,
  Square,
  Trash2,
} from "lucide-react";
import { TaskBadgeIcon } from "../components/Icons";
import { GALLERY_TASKS, MODEL_PREVIEW_ITEMS, type ModelPreviewItem } from "../data/galleryCatalog";
import type {
  ConnectionSnapshot,
  ModelDownloadStatusDto,
  ModelRuntimeResponse,
  ModelsResponse,
  ServerModelDto,
} from "../types";

interface ModelsScreenProps {
  snapshot: ConnectionSnapshot | null;
  modelsData: ModelsResponse | null;
  runtimeState: ModelRuntimeResponse | null;
  pendingRuntimeOp: { type: "load" | "unload"; modelName?: string } | null;
  hfTokenConfigured: boolean;
  loadingModels: boolean;
  actionError: string | null;
  runtimeWarnings?: string[];
  openedFromTaskId?: string | null;
  animateEntrance?: boolean;
  onBackToHome?: () => void;
  onOpenChat?: () => void;
  forceableLoadAttempt?: {
    modelName: string;
    taskId?: string;
    maxTokens?: number | null;
  } | null;
  licensePrompt?: {
    modelName: string;
    taskId?: string;
    modelId: string;
    licenseUrl: string;
    message: string;
  } | null;
  onDismissLicensePrompt?: () => void;
  onOpenExternalUrl?: (url: string) => void;
  onOpenModelLicensePage?: (
    modelName: string,
    taskId?: string,
    message?: string | null,
  ) => void;
  onRefreshModels: (refreshCatalog?: boolean) => Promise<void>;
  onSaveHfToken: (token: string) => Promise<boolean>;
  onClearHfToken: () => Promise<boolean>;
  onStartDownload: (modelName: string, taskId?: string) => Promise<void>;
  onCancelDownload: (modelName: string) => Promise<void>;
  onDeleteModel: (modelName: string) => Promise<void>;
  onLoadModel: (
    modelName: string,
    taskId?: string,
    force?: boolean,
    maxTokens?: number | null,
  ) => Promise<boolean>;
  onUnloadModel: () => Promise<void>;
}

type ModelFilter = "all" | "recommended" | "llm_chat" | "llm_prompt_lab" | "downloaded";

function formatBytes(bytes: number): string {
  if (!Number.isFinite(bytes) || bytes <= 0) return "0 B";
  const units = ["B", "KB", "MB", "GB", "TB"];
  let value = bytes;
  let unitIdx = 0;
  while (value >= 1024 && unitIdx < units.length - 1) {
    value /= 1024;
    unitIdx += 1;
  }
  const decimals = unitIdx >= 2 ? 1 : 0;
  return `${value.toFixed(decimals)} ${units[unitIdx]}`;
}

function formatStorageMb(freeMb?: number | null): string | null {
  if (freeMb == null || freeMb < 0) return null;
  if (freeMb >= 1024) {
    return `${(freeMb / 1024).toFixed(1)} GB free`;
  }
  return `${freeMb} MB free`;
}

function formatSpeed(bps: number): string {
  if (!Number.isFinite(bps) || bps <= 0) return "";
  return `${formatBytes(bps)}/s`;
}

function formatEta(remainingMs: number): string {
  if (!Number.isFinite(remainingMs) || remainingMs <= 0) return "";
  const totalSec = Math.ceil(remainingMs / 1000);
  if (totalSec < 60) return `${totalSec}s left`;
  const mins = Math.floor(totalSec / 60);
  const secs = totalSec % 60;
  return `${mins}m ${secs}s left`;
}

function stripMarkdownLinks(text: string): string {
  return text.replace(/\[([^\]]+)\]\([^)]+\)/g, "$1");
}

function statusChipInfo(
  status: ModelDownloadStatusDto,
  runtimeBadge: { loaded: boolean; loading: boolean; unloading: boolean; taskId?: string | null },
): {
  label: string;
  variant: "ok" | "warn" | "err" | "neutral";
} {
  if (runtimeBadge.unloading) {
    return { label: "Unloading...", variant: "warn" };
  }
  if (runtimeBadge.loading) {
    return { label: "Loading...", variant: "warn" };
  }
  if (runtimeBadge.loaded) {
    const taskLabel = runtimeBadge.taskId === "llm_prompt_lab" ? "Prompt Lab" : "AI Chat";
    return { label: `Loaded (${taskLabel})`, variant: "ok" };
  }
  if (status.authError === "NEEDS_SIGN_IN") {
    return { label: "HF token required", variant: "err" };
  }
  if (status.authError === "NEEDS_LICENSE_ACCEPTANCE") {
    return { label: "Accept HF license", variant: "err" };
  }
  switch (status.status) {
    case "SUCCEEDED":
      return { label: "Downloaded", variant: "ok" };
    case "IN_PROGRESS":
      return {
        label: `Downloading ${Math.round(status.progressPercent)}%`,
        variant: "warn",
      };
    case "UNZIPPING":
      return { label: "Unzipping...", variant: "warn" };
    case "PARTIALLY_DOWNLOADED":
      return {
        label: `Paused ${Math.round(status.progressPercent)}%`,
        variant: "warn",
      };
    case "FAILED":
      return { label: "Download failed", variant: "err" };
    case "UNAVAILABLE":
      return { label: "Unavailable", variant: "neutral" };
    default:
      return { label: "Not downloaded", variant: "neutral" };
  }
}

function authOrFailureHint(
  status: ModelDownloadStatusDto,
  hfTokenConfigured: boolean,
): string | null {
  if (status.authError === "NEEDS_SIGN_IN") {
    return hfTokenConfigured
      ? "Hugging Face rejected the saved token (HTTP 401). Verify you saved a valid hf_... token with Read access above and retry."
      : "Hugging Face requires an access token for this repository. Save your hf_... token above and retry.";
  }
  if (status.authError === "NEEDS_LICENSE_ACCEPTANCE") {
    return "Your Hugging Face token is valid, but you need to accept this model's license terms on Hugging Face before downloading.";
  }
  if (status.failureReason === "OUT_OF_STORAGE") {
    return "Not enough free storage on the phone to download this model.";
  }
  if (
    status.errorMessage &&
    /no internet connection|connection lost/i.test(status.errorMessage)
  ) {
    return /connection lost/i.test(status.errorMessage)
      ? "Phone lost its internet connection while downloading. Reconnect your mobile to Wi-Fi or mobile data and retry."
      : "No internet connection on your mobile. Connect your phone to Wi-Fi or mobile data to download this model.";
  }
  return status.errorMessage ?? null;
}

function previewStatusToDto(item: ModelPreviewItem): ModelDownloadStatusDto {
  switch (item.status) {
    case "loaded":
    case "downloaded":
      return {
        status: "SUCCEEDED",
        receivedBytes: 1,
        totalBytes: 1,
        bytesPerSecond: 0,
        remainingMs: 0,
        progressPercent: 100,
        updatedAtMs: 0,
      };
    case "downloading":
      return {
        status: "IN_PROGRESS",
        receivedBytes: item.progressPct ?? 0,
        totalBytes: 100,
        bytesPerSecond: 0,
        remainingMs: 0,
        progressPercent: item.progressPct ?? 0,
        updatedAtMs: 0,
      };
    default:
      return {
        status: "NOT_DOWNLOADED",
        receivedBytes: 0,
        totalBytes: 0,
        bytesPerSecond: 0,
        remainingMs: 0,
        progressPercent: 0,
        updatedAtMs: 0,
      };
  }
}

export const ModelsScreen: React.FC<ModelsScreenProps> = ({
  snapshot,
  modelsData,
  runtimeState,
  pendingRuntimeOp,
  hfTokenConfigured,
  loadingModels,
  actionError,
  runtimeWarnings = [],
  openedFromTaskId = null,
  animateEntrance = true,
  onBackToHome,
  onOpenChat,
  forceableLoadAttempt,
  licensePrompt,
  onDismissLicensePrompt,
  onOpenExternalUrl,
  onOpenModelLicensePage,
  onRefreshModels,
  onSaveHfToken,
  onClearHfToken,
  onStartDownload,
  onCancelDownload,
  onDeleteModel,
  onLoadModel,
  onUnloadModel,
}) => {
  const [hfToken, setHfToken] = useState("");
  const [tokenNotice, setTokenNotice] = useState<string | null>(null);
  const [tokenBusy, setTokenBusy] = useState(false);
  const [busyModel, setBusyModel] = useState<string | null>(null);
  const [selectedTasks, setSelectedTasks] = useState<Record<string, string>>({});
  const [filter, setFilter] = useState<ModelFilter>(
    openedFromTaskId === "llm_chat" || openedFromTaskId === "llm_prompt_lab"
      ? openedFromTaskId
      : "all",
  );
  const [searchQuery, setSearchQuery] = useState("");

  useEffect(() => {
    if (openedFromTaskId === "llm_chat" || openedFromTaskId === "llm_prompt_lab") {
      setFilter(openedFromTaskId);
    } else if (!openedFromTaskId) {
      setFilter("all");
    }
  }, [openedFromTaskId]);

  const openedTaskMeta = useMemo(
    () =>
      openedFromTaskId
        ? GALLERY_TASKS.find((task) => task.id === openedFromTaskId) ?? null
        : null,
    [openedFromTaskId],
  );

  const isTauri = typeof window !== "undefined" && "__TAURI_INTERNALS__" in window;
  const isConnected = snapshot?.phase === "connected";

  const confirmedLoadedName = runtimeState
    ? runtimeState.state === "LOADED"
      ? runtimeState.modelName ?? null
      : null
    : modelsData?.loadedModel ?? snapshot?.lastStatus?.loadedModel ?? null;

  const anyRuntimeBusy =
    pendingRuntimeOp != null ||
    runtimeState?.state === "LOADING" ||
    runtimeState?.state === "UNLOADING";

  const displayedModels: ServerModelDto[] = useMemo(() => {
    const sourceModels: ServerModelDto[] = modelsData
      ? modelsData.models
      : !isTauri
        ? MODEL_PREVIEW_ITEMS.map((p) => ({
            name: p.name,
            normalizedName: p.id,
            modelId: p.repo,
            displayName: p.name,
            description: "",
            sizeInBytes: 0,
            totalBytes: 0,
            minDeviceMemoryInGb: null,
            recommendedForDevice: Boolean(p.recommendedA22),
            taskIds: ["llm_chat", "llm_prompt_lab"],
            bestForTaskIds: [],
            supportsImage: false,
            supportsAudio: false,
            isZip: false,
            recommendedMaxTokens: snapshot?.lastStatus?.recommendedMaxTokens ?? 1024,
            defaultBackend: snapshot?.lastStatus?.defaultBackend ?? "CPU",
            downloadUrl: "",
            downloadFileName: "",
            version: "",
            loaded: confirmedLoadedName === p.name || p.status === "loaded",
            downloadStatus: previewStatusToDto(p),
          }))
        : [];

    const query = searchQuery.trim().toLowerCase();
    return sourceModels.filter((model) => {
      if (filter === "recommended" && !model.recommendedForDevice) return false;
      if (filter === "llm_chat" && !model.taskIds.includes("llm_chat")) return false;
      if (filter === "llm_prompt_lab" && !model.taskIds.includes("llm_prompt_lab")) return false;
      if (filter === "downloaded" && model.downloadStatus.status !== "SUCCEEDED") return false;
      if (!query) return true;
      return (
        model.name.toLowerCase().includes(query) ||
        model.displayName.toLowerCase().includes(query) ||
        model.modelId.toLowerCase().includes(query)
      );
    });
  }, [modelsData, isTauri, snapshot, confirmedLoadedName, filter, searchQuery]);

  const handleSaveToken = async () => {
    if (!hfToken.trim()) return;
    setTokenBusy(true);
    setTokenNotice(null);
    const ok = await onSaveHfToken(hfToken);
    setTokenBusy(false);
    if (ok) {
      setHfToken("");
      setTokenNotice("Saved to phone DataStore");
    }
  };

  const handleClearToken = async () => {
    setTokenBusy(true);
    setTokenNotice(null);
    const ok = await onClearHfToken();
    setTokenBusy(false);
    if (ok) {
      setTokenNotice("Cleared from phone");
    }
  };

  const freeStorageLabel = formatStorageMb(modelsData?.freeStorageMb);

  const runtimeChipVariant: "ok" | "warn" | "err" | "neutral" =
    runtimeState?.state === "LOADED"
      ? "ok"
      : runtimeState?.state === "ERROR"
        ? "err"
        : runtimeState?.state === "LOADING" ||
            runtimeState?.state === "UNLOADING" ||
            pendingRuntimeOp != null
          ? "warn"
          : "neutral";

  const runtimeLabel = pendingRuntimeOp
    ? pendingRuntimeOp.type === "load"
      ? `Loading ${pendingRuntimeOp.modelName ?? "model"}...`
      : "Unloading..."
    : runtimeState?.state === "LOADED" && runtimeState.modelName
      ? `Active: ${runtimeState.modelName}`
      : runtimeState?.state ?? "IDLE";

  return (
    <div
      className={`centered-content ${animateEntrance ? "models-stagger" : ""}`}
      style={
        {
          "--model-list-base-delay": openedTaskMeta ? "110ms" : "0ms",
        } as React.CSSProperties
      }
    >
      {openedTaskMeta && (
        <section
          className={`task-header-banner ${animateEntrance ? "task-header-animated" : ""}`}
          aria-label={`${openedTaskMeta.label} task header`}
        >
          <div className="task-header-top-row">
            <div className="task-header-identity">
              <div className="task-header-icon-wrap">
                <TaskBadgeIcon
                  shape={openedTaskMeta.shape}
                  color={openedTaskMeta.color}
                  glyph={openedTaskMeta.glyph}
                  size={48}
                />
              </div>
              <div>
                <h1 className="page-title task-header-title-wrap">{openedTaskMeta.label}</h1>
                <p className="muted task-header-desc-wrap" style={{ margin: "2px 0 0" }}>
                  {openedTaskMeta.description} · Select or load a model on your phone
                </p>
              </div>
            </div>
            <div className="btn-row">
              {onBackToHome && (
                <button
                  type="button"
                  className="m3-btn tonal sm"
                  onClick={onBackToHome}
                >
                  <ArrowLeft size={14} />
                  Back to Home
                </button>
              )}
              {onOpenChat && confirmedLoadedName && (
                <button
                  type="button"
                  className="m3-btn filled sm"
                  onClick={onOpenChat}
                >
                  <MessageSquare size={14} />
                  Open in Chat
                </button>
              )}
            </div>
          </div>
        </section>
      )}

      <div className="toolbar-row">
        <div>
          {!openedTaskMeta && <h1 className="page-title">Models</h1>}
          <p className="muted" style={{ margin: openedTaskMeta ? "0" : "4px 0 0" }}>
            Download and load LiteRT-LM models on your phone ({snapshot?.lastStatus?.recommendedMaxTokens ?? 1024} default tokens).
          </p>
        </div>

        <div className="btn-row">
          {freeStorageLabel && (
            <span className="status-chip neutral">
              <HardDrive size={13} />
              {freeStorageLabel}
            </span>
          )}
          <span className={`status-chip ${isConnected ? "ok" : "neutral"}`}>
            <span className="status-dot" />
            {isConnected
              ? modelsData
                ? `${modelsData.models.length} models (${modelsData.allowlistSource})`
                : "Syncing catalog..."
              : isTauri
                ? "Connect phone first"
                : "Preview layout"}
          </span>
          {isConnected && (
            <button
              type="button"
              className="m3-btn tonal sm"
              onClick={() => void onRefreshModels(true)}
              disabled={loadingModels}
            >
              <RefreshCw size={14} />
              {loadingModels ? "Refreshing..." : "Refresh Catalog"}
            </button>
          )}
        </div>
      </div>

      {actionError && (
        <div
          className="error-banner"
          role="alert"
          style={{
            position: "sticky",
            top: 8,
            zIndex: 10,
            display: "flex",
            alignItems: "center",
            justifyContent: "space-between",
            gap: 12,
            flexWrap: "wrap",
          }}
        >
          <span style={{ flex: 1 }}>{actionError}</span>
          {forceableLoadAttempt && (
            <button
              type="button"
              className="m3-btn danger-tonal sm"
              disabled={(!isConnected && isTauri) || anyRuntimeBusy}
              onClick={() =>
                void onLoadModel(
                  forceableLoadAttempt.modelName,
                  forceableLoadAttempt.taskId,
                  true,
                  forceableLoadAttempt.maxTokens ?? null,
                )
              }
            >
              <Play size={13} />
              Load anyway
            </button>
          )}
        </div>
      )}

      {runtimeWarnings.length > 0 && (
        <div className="warning-banner" role="status">
          {runtimeWarnings.join(" · ")}
        </div>
      )}

      {isConnected && runtimeState && (
        <section className="m3-card" aria-label="Phone runtime status">
          <div className="card-header">
            <h2 className="card-title">
              <Cpu size={18} />
              Phone Inference Runtime
            </h2>
            <div className="btn-row">
              <span className={`status-chip ${runtimeChipVariant}`}>
                <span className="status-dot" />
                {runtimeLabel}
              </span>
              {runtimeState.state === "LOADED" && (
                <button
                  type="button"
                  className="m3-btn tonal sm"
                  onClick={() => void onUnloadModel()}
                  disabled={anyRuntimeBusy}
                >
                  <Square size={13} />
                  {pendingRuntimeOp?.type === "unload" ? "Unloading..." : "Unload"}
                </button>
              )}
            </div>
          </div>

          <div className="model-meta-line">
            <span>
              {[
                `Free RAM: ${runtimeState.preflight.availMemMb} / ${runtimeState.preflight.totalMemMb} MB`,
                `Thermal: ${runtimeState.preflight.thermalStatus}`,
                runtimeState.backend,
                runtimeState.maxTokens != null ? `${runtimeState.maxTokens} tokens` : null,
                runtimeState.loadDurationMs != null
                  ? `Loaded in ${(runtimeState.loadDurationMs / 1000).toFixed(1)}s`
                  : null,
              ]
                .filter(Boolean)
                .join(" · ")}
            </span>
          </div>

          {runtimeState.preflight.warning && (
            <div className="warning-banner">{runtimeState.preflight.warning}</div>
          )}
          {runtimeState.preflight.reason && (
            <div className="error-banner" style={{ marginTop: 8 }}>
              {runtimeState.preflight.reason}
            </div>
          )}
          {runtimeState.lastError && runtimeState.state === "ERROR" && (
            <div className="error-banner" style={{ marginTop: 8 }}>
              {runtimeState.lastError}
            </div>
          )}
        </section>
      )}

      {isTauri && !isConnected && (
        <section className="m3-card">
          <p style={{ margin: 0 }} className="muted">
            Connect and pair your phone over USB in the <strong>Connection</strong> tab to browse
            the phone&apos;s model catalog, configure your Hugging Face token, and load/manage models.
          </p>
        </section>
      )}

      <section className="m3-card">
        <div className="card-header">
          <h2 className="card-title">
            <KeyRound size={18} />
            Hugging Face Access Token
          </h2>
          <div className="btn-row">
            {tokenNotice && (
              <span className="status-chip ok">
                <span className="status-dot" />
                {tokenNotice}
              </span>
            )}
            <span className={`status-chip ${hfTokenConfigured ? "ok" : "neutral"}`}>
              <span className="status-dot" />
              {hfTokenConfigured ? "Token configured on phone" : "No token configured"}
            </span>
          </div>
        </div>
        <div className="token-bar">
          <input
            type="password"
            className="m3-input"
            placeholder="hf_... (required for gated Gemma repositories)"
            value={hfToken}
            onChange={(e) => {
              setHfToken(e.target.value);
              setTokenNotice(null);
            }}
            aria-label="Hugging Face access token"
            disabled={!isConnected && isTauri}
          />
          <button
            type="button"
            className="m3-btn tonal"
            onClick={() => void handleSaveToken()}
            disabled={(!isConnected && isTauri) || tokenBusy || hfToken.trim().length === 0}
          >
            {tokenBusy ? "Saving..." : "Save Token"}
          </button>
          {hfTokenConfigured && (
            <button
              type="button"
              className="m3-btn danger-tonal"
              onClick={() => void handleClearToken()}
              disabled={(!isConnected && isTauri) || tokenBusy}
            >
              Clear Token
            </button>
          )}
        </div>
      </section>

      <div className="toolbar-row">
        <div className="filter-bar" role="tablist" aria-label="Filter models">
          {(
            [
              ["all", "All"],
              ["recommended", "Recommended"],
              ["llm_chat", "AI Chat"],
              ["llm_prompt_lab", "Prompt Lab"],
              ["downloaded", "Downloaded"],
            ] as const
          ).map(([id, label]) => (
            <button
              key={id}
              type="button"
              className={`filter-pill ${filter === id ? "active" : ""}`}
              onClick={() => setFilter(id)}
            >
              {label}
            </button>
          ))}
        </div>

        <input
          type="search"
          className="m3-input"
          style={{ maxWidth: 280 }}
          placeholder="Search models..."
          value={searchQuery}
          onChange={(e) => setSearchQuery(e.target.value)}
          aria-label="Search models"
        />
      </div>

      <section className="models-grid" aria-label="Models list">
        {displayedModels.length === 0 && (
          <div className="m3-card">
            <p className="muted" style={{ margin: 0 }}>
              {isConnected && loadingModels
                ? "Loading catalog from phone..."
                : "No models match the selected filter."}
            </p>
          </div>
        )}

        {displayedModels.map((model, idx) => {
          const status = model.downloadStatus;
          const isThisLoaded = runtimeState
            ? runtimeState.state === "LOADED" && runtimeState.modelName === model.name
            : model.loaded || confirmedLoadedName === model.name;
          const isThisLoading =
            (pendingRuntimeOp?.type === "load" && pendingRuntimeOp.modelName === model.name) ||
            (runtimeState?.state === "LOADING" && runtimeState.modelName === model.name);
          const isThisUnloading =
            (pendingRuntimeOp?.type === "unload" && isThisLoaded) ||
            (runtimeState?.state === "UNLOADING" && runtimeState.modelName === model.name);
          const isProtectedByRuntime = isThisLoaded || isThisLoading || isThisUnloading;

          const chip = statusChipInfo(status, {
            loaded: isThisLoaded,
            loading: isThisLoading,
            unloading: isThisUnloading,
            taskId: runtimeState?.taskId,
          });
          const hint =
            status.status === "FAILED" ||
            status.authError != null ||
            status.failureReason != null
              ? authOrFailureHint(status, hfTokenConfigured)
              : null;
          const activeDownload =
            status.status === "IN_PROGRESS" || status.status === "UNZIPPING";
          const partialDownload = status.status === "PARTIALLY_DOWNLOADED";
          const downloaded = status.status === "SUCCEEDED";
          const failed = status.status === "FAILED";
          const modelBusy = busyModel === model.name;

          const supportedTaskChoices = model.taskIds.filter(
            (id) => id === "llm_chat" || id === "llm_prompt_lab",
          );
          const selectedTask =
            selectedTasks[model.name] ?? supportedTaskChoices[0] ?? "llm_chat";
          const previewItem = MODEL_PREVIEW_ITEMS.find((p) => p.name === model.name);

          return (
            <article
              key={model.name}
              className="m3-card model-card-animated"
              style={{ "--item-index": idx } as React.CSSProperties}
            >
              <div className="model-card-header">
                <div className="model-card-identity">
                  <TaskBadgeIcon
                    shape={previewItem?.shape ?? "pantegon"}
                    color={previewItem?.color ?? (model.recommendedForDevice ? "green" : "blue")}
                    glyph={previewItem?.glyph ?? "forum"}
                    size={40}
                  />
                  <div>
                    <div className="model-name">{model.displayName || model.name}</div>
                    <div className="model-repo">{model.modelId || model.downloadFileName}</div>
                  </div>
                </div>
                <span className={`status-chip ${chip.variant}`}>
                  <span className="status-dot" />
                  {chip.label}
                </span>
              </div>

              {model.description && (
                <p className="model-desc">{stripMarkdownLinks(model.description)}</p>
              )}

              <div className="model-meta-line">
                <span>
                  {[
                    model.totalBytes > 0 ? formatBytes(model.totalBytes) : null,
                    model.minDeviceMemoryInGb != null ? `${model.minDeviceMemoryInGb} GB RAM min` : null,
                    `${model.defaultBackend} · ${model.recommendedMaxTokens} tokens`,
                    model.recommendedForDevice ? "Recommended" : null,
                  ]
                    .filter(Boolean)
                    .join(" · ")}
                </span>
              </div>

              {(activeDownload || partialDownload) && (
                <>
                  <div
                    className="m3-progress-track"
                    role="progressbar"
                    aria-valuenow={Math.round(status.progressPercent)}
                    aria-valuemin={0}
                    aria-valuemax={100}
                  >
                    <div
                      className="m3-progress-fill"
                      style={{
                        width: `${Math.min(100, Math.max(0, status.progressPercent))}%`,
                      }}
                    />
                  </div>
                  <div className="download-telemetry">
                    <span>
                      {formatBytes(status.receivedBytes)} /{" "}
                      {formatBytes(status.totalBytes || model.totalBytes)}
                    </span>
                    <span>
                      {[formatSpeed(status.bytesPerSecond), formatEta(status.remainingMs)]
                        .filter(Boolean)
                        .join(" · ")}
                    </span>
                  </div>
                </>
              )}

              {hint && <div className="warning-banner">{hint}</div>}

              <div className="btn-row">
                {!downloaded && !activeDownload && (
                  <button
                    type="button"
                    className="m3-btn filled sm"
                    disabled={(!isConnected && isTauri) || modelBusy}
                    onClick={() => {
                      setBusyModel(model.name);
                      void onStartDownload(model.name, selectedTask).finally(() =>
                        setBusyModel(null),
                      );
                    }}
                  >
                    {failed ? <RotateCcw size={14} /> : <Download size={14} />}
                    {partialDownload ? "Resume" : failed ? "Retry" : "Download"}
                  </button>
                )}

                {status.authError === "NEEDS_LICENSE_ACCEPTANCE" && onOpenModelLicensePage && (
                  <button
                    type="button"
                    className="m3-btn tonal sm"
                    disabled={!isConnected && isTauri}
                    onClick={() =>
                      onOpenModelLicensePage(model.name, selectedTask, hint)
                    }
                  >
                    <ExternalLink size={14} />
                    Open License
                  </button>
                )}

                {activeDownload && (
                  <button
                    type="button"
                    className="m3-btn outlined sm"
                    disabled={!isConnected || modelBusy}
                    onClick={() => {
                      setBusyModel(model.name);
                      void onCancelDownload(model.name).finally(() => setBusyModel(null));
                    }}
                  >
                    Cancel
                  </button>
                )}

                {downloaded && !isThisLoaded && (
                  <>
                    {supportedTaskChoices.length > 1 && (
                      <select
                        className="filter-pill"
                        value={selectedTask}
                        disabled={anyRuntimeBusy || (!isConnected && isTauri)}
                        aria-label={`Select task for ${model.name}`}
                        onChange={(e) =>
                          setSelectedTasks((prev) => ({
                            ...prev,
                            [model.name]: e.target.value,
                          }))
                        }
                      >
                        {supportedTaskChoices.map((tid) => (
                          <option key={tid} value={tid}>
                            {tid === "llm_prompt_lab" ? "Prompt Lab" : "AI Chat"}
                          </option>
                        ))}
                      </select>
                    )}
                    <button
                      type="button"
                      className="m3-btn filled sm"
                      disabled={(!isConnected && isTauri) || anyRuntimeBusy || modelBusy}
                      onClick={() => void onLoadModel(model.name, selectedTask)}
                    >
                      <Play size={14} />
                      {isThisLoading ? "Loading..." : "Load"}
                    </button>
                  </>
                )}

                {isThisLoaded && (
                  <>
                    {onOpenChat && (
                      <button
                        type="button"
                        className="m3-btn filled sm"
                        onClick={onOpenChat}
                      >
                        <MessageSquare size={14} />
                        Open Chat
                      </button>
                    )}
                    <button
                      type="button"
                      className="m3-btn tonal sm"
                      disabled={(!isConnected && isTauri) || anyRuntimeBusy}
                      onClick={() => void onUnloadModel()}
                    >
                      <Square size={14} />
                      {isThisUnloading ? "Unloading..." : "Unload"}
                    </button>
                  </>
                )}

                {(downloaded || partialDownload || failed) && (
                  <button
                    type="button"
                    className="m3-btn danger-tonal sm"
                    disabled={
                      (!isConnected && isTauri) ||
                      modelBusy ||
                      isProtectedByRuntime
                    }
                    title={
                      isProtectedByRuntime
                        ? "Unload model before deleting"
                        : "Delete model files from phone"
                    }
                    onClick={() => {
                      setBusyModel(model.name);
                      void onDeleteModel(model.name).finally(() => setBusyModel(null));
                    }}
                  >
                    <Trash2 size={14} />
                    Delete
                  </button>
                )}
              </div>
            </article>
          );
        })}
      </section>

      {licensePrompt && (
        <div
          className="modal-backdrop"
          role="dialog"
          aria-modal="true"
          aria-labelledby="license-modal-title"
        >
          <div className="m3-card modal-card">
            <div className="card-header">
              <h2 id="license-modal-title" className="card-title">
                <ExternalLink size={18} />
                Acknowledge Model License
              </h2>
            </div>
            <p style={{ margin: 0 }}>
              <strong>{licensePrompt.modelName}</strong> ({licensePrompt.modelId}) is gated on
              Hugging Face and requires license approval before downloading.
            </p>
            <p className="muted" style={{ margin: 0 }}>
              We opened the Hugging Face page in your browser. Sign in and click{" "}
              <strong>Acknowledge license</strong>, then return here and click{" "}
              <strong>Retry Download</strong>.
            </p>
            <p className="muted" style={{ margin: 0, wordBreak: "break-all", fontSize: 12 }}>
              {licensePrompt.licenseUrl}
            </p>
            <div className="btn-row" style={{ justifyContent: "flex-end", marginTop: 8 }}>
              {onOpenExternalUrl && (
                <button
                  type="button"
                  className="m3-btn outlined sm"
                  onClick={() => onOpenExternalUrl(licensePrompt.licenseUrl)}
                >
                  <ExternalLink size={13} />
                  Open License Page
                </button>
              )}
              {onDismissLicensePrompt && (
                <button
                  type="button"
                  className="m3-btn outlined sm"
                  onClick={onDismissLicensePrompt}
                >
                  Close
                </button>
              )}
              <button
                type="button"
                className="m3-btn filled sm"
                onClick={() => {
                  const { modelName, taskId } = licensePrompt;
                  onDismissLicensePrompt?.();
                  void onStartDownload(modelName, taskId);
                }}
              >
                <RotateCcw size={13} />
                Retry Download
              </button>
            </div>
          </div>
        </div>
      )}
    </div>
  );
};
