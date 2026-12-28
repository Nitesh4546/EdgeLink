import { useCallback, useEffect, useLayoutEffect, useRef, useState } from "react";
import { invoke } from "@tauri-apps/api/core";
import { listen } from "@tauri-apps/api/event";
import { HardDrive, Home, Info, Menu, MessageSquare, Moon, Sun, Usb } from "lucide-react";
import { EdgeLinkLogoMark } from "./components/Icons";
import { SplashOverlay, shouldSkipSplash } from "./components/SplashOverlay";
import { AboutScreen } from "./screens/AboutScreen";
import { ChatScreen } from "./screens/ChatScreen";
import { ConnectionScreen } from "./screens/ConnectionScreen";
import { HomeScreen } from "./screens/HomeScreen";
import { ModelsScreen } from "./screens/ModelsScreen";
import { chatStore } from "./store/chatStore";
import type {
  ChatStreamUiEvent,
  ChatSummaryDto,
  ConnectionPhase,
  ConnectionSnapshot,
  DeleteModelResponse,
  DownloadActionResponse,
  DownloadProgressEvent,
  DownloadSnapshotEvent,
  HfTokenStatusResponse,
  LoadModelResponse,
  ModelDownloadStatusDto,
  ModelRuntimeResponse,
  ModelsResponse,
  TasksResponse,
  UnloadModelResponse,
} from "./types";

type ScreenId = "connection" | "home" | "models" | "chat" | "about";

const SCREEN_ORDER: Record<ScreenId, number> = {
  connection: 0,
  home: 1,
  models: 2,
  chat: 3,
  about: 4,
};

const ANDROID_EASE_OUT_EXPO = "cubic-bezier(0.16, 1, 0.3, 1)";
const ANDROID_NAV_DURATION_MS = 500;

type PendingScreenTransition =
  | { kind: "slide"; direction: number }
  | { kind: "flip-open"; sourceRect: DOMRect; taskId: string; cardKey: string }
  | { kind: "flip-close"; fromRect: DOMRect; taskId: string; cardKey: string }
  | null;

function prefersReducedMotion(): boolean {
  return (
    typeof window !== "undefined" &&
    Boolean(window.matchMedia?.("(prefers-reduced-motion: reduce)").matches)
  );
}

const PHASE_LABELS: Record<ConnectionPhase, string> = {
  adb_missing: "ADB Not Installed",
  waiting_for_device: "Waiting for USB",
  waiting_for_handshake: "Waiting for Handshake",
  awaiting_approval: "Pairing Pending",
  connected: "Connected",
  stale_token: "Session Expired",
};

function isTauriRuntime(): boolean {
  return typeof window !== "undefined" && "__TAURI_INTERNALS__" in window;
}

function initialScreenFromUrl(): ScreenId {
  if (typeof window === "undefined") return "connection";
  const screen = new URLSearchParams(window.location.search).get("screen");
  if (screen === "home" || screen === "models" || screen === "chat" || screen === "connection") {
    return screen;
  }
  return "connection";
}

function initialThemeFromUrl(): "light" | "dark" | null {
  if (typeof window === "undefined") return null;
  const theme = new URLSearchParams(window.location.search).get("theme");
  if (theme === "light" || theme === "dark") {
    return theme;
  }
  return null;
}

function applyDownloadPatch(
  prev: ModelsResponse | null,
  modelName: string,
  status: ModelDownloadStatusDto,
): ModelsResponse | null {
  if (!prev) return prev;
  let updatedAny = false;
  const models = prev.models.map((model) => {
    if (model.name !== modelName) return model;
    updatedAny = true;
    return { ...model, downloadStatus: status };
  });
  return updatedAny ? { ...prev, models } : prev;
}

function syncLoadedModelInCatalog(
  prev: ModelsResponse | null,
  loadedModelName: string | null | undefined,
): ModelsResponse | null {
  if (!prev) return prev;
  const target = loadedModelName ?? null;
  return {
    ...prev,
    loadedModel: target,
    models: prev.models.map((m) => ({ ...m, loaded: target != null && m.name === target })),
  };
}

export default function App() {
  const [activeScreen, setActiveScreen] = useState<ScreenId>(initialScreenFromUrl);
  const [showSplash, setShowSplash] = useState<boolean>(() => !shouldSkipSplash());
  const [openedFromTaskId, setOpenedFromTaskId] = useState<string | null>(null);
  const [homeAnimationEnabled, setHomeAnimationEnabled] = useState<boolean>(true);
  const [flipGhostMeta, setFlipGhostMeta] = useState<{
    taskId: string;
    rect: DOMRect;
  } | null>(null);
  const stageRef = useRef<HTMLDivElement | null>(null);
  const ghostRef = useRef<HTMLDivElement | null>(null);
  const activeAnimationsRef = useRef<Animation[]>([]);
  const pendingTransitionRef = useRef<PendingScreenTransition>(null);
  const lastOpenedCardRef = useRef<{
    cardKey: string;
    taskId: string;
    rect: DOMRect;
  } | null>(null);
  const [themeOverride, setThemeOverride] = useState<"light" | "dark" | null>(initialThemeFromUrl);
  const [suppressThemeTooltip, setSuppressThemeTooltip] = useState(false);
  const [drawerExpanded, setDrawerExpanded] = useState(true);
  const [snapshot, setSnapshot] = useState<ConnectionSnapshot | null>(null);
  const [busyAction, setBusyAction] = useState<string | null>(null);
  const [uiError, setUiError] = useState<string | null>(null);
  const [alwaysAllowChecked, setAlwaysAllowChecked] = useState(false);

  const [tasksData, setTasksData] = useState<TasksResponse | null>(null);
  const [loadingTasks, setLoadingTasks] = useState(false);
  const [modelsData, setModelsData] = useState<ModelsResponse | null>(null);
  const [loadingModels, setLoadingModels] = useState(false);
  const [hfTokenConfigured, setHfTokenConfigured] = useState(false);
  const [modelsError, setModelsError] = useState<string | null>(null);
  const [modelsWarnings, setModelsWarnings] = useState<string[]>([]);

  const [runtimeState, setRuntimeState] = useState<ModelRuntimeResponse | null>(null);
  const [pendingRuntimeOp, setPendingRuntimeOp] = useState<{
    type: "load" | "unload";
    modelName?: string;
  } | null>(null);
  const [forceableLoadAttempt, setForceableLoadAttempt] = useState<{
    modelName: string;
    taskId?: string;
    maxTokens?: number | null;
  } | null>(null);
  const [licensePrompt, setLicensePrompt] = useState<{
    modelName: string;
    taskId?: string;
    modelId: string;
    licenseUrl: string;
    message: string;
  } | null>(null);
  const pendingLicenseCheckModelRef = useRef<string | null>(null);
  const modelsDataRef = useRef<ModelsResponse | null>(null);
  const openModelLicensePage = useCallback(
    (modelName: string, taskId?: string, errorMessage?: string | null) => {
      const catalogModel = modelsDataRef.current?.models.find(
        (m) => m.name === modelName,
      );
      const modelId = catalogModel?.modelId || modelName;
      const licenseUrl = catalogModel?.modelId
        ? `https://huggingface.co/${catalogModel.modelId}`
        : catalogModel?.downloadUrl?.split("/resolve/")[0] ||
          `https://huggingface.co/${modelId}`;
      setLicensePrompt({
        modelName,
        taskId,
        modelId,
        licenseUrl,
        message:
          errorMessage ||
          "Hugging Face requires you to acknowledge this model's license before downloading.",
      });
      void invoke("open_external_url", { url: licenseUrl }).catch((err) => {
        setModelsError(String(err));
      });
    },
    [],
  );

  useEffect(() => {
    if (themeOverride) {
      document.documentElement.setAttribute("data-theme", themeOverride);
    } else {
      document.documentElement.removeAttribute("data-theme");
    }
  }, [themeOverride]);

  const effectiveIsDark =
    themeOverride === "dark" ||
    (themeOverride === null &&
      typeof window !== "undefined" &&
      window.matchMedia?.("(prefers-color-scheme: dark)").matches);

  useEffect(() => {
    modelsDataRef.current = modelsData;
  }, [modelsData]);

  const refreshCachedChats = useCallback(async () => {
    if (!isTauriRuntime()) return;
    try {
      const cached = await invoke<ChatSummaryDto[]>("get_cached_chats");
      chatStore.applyCachedChats(cached);
    } catch {
      // Ignore cache read error on startup
    }
  }, []);

  const syncChatsFromPhone = useCallback(async () => {
    if (!isTauriRuntime()) return;
    try {
      const synced = await invoke<ChatSummaryDto[]>("sync_chats");
      chatStore.applyPhoneSyncedChats(synced);
    } catch {
      await refreshCachedChats();
    }
  }, [refreshCachedChats]);

  const loadSnapshot = useCallback(async () => {
    if (!isTauriRuntime()) return;
    try {
      const state = await invoke<ConnectionSnapshot>("get_connection_state");
      setSnapshot(state);
    } catch (err) {
      setUiError(String(err));
    }
  }, []);

  const refreshTasks = useCallback(async (refresh = false) => {
    if (!isTauriRuntime()) return;
    setLoadingTasks(true);
    try {
      const res = await invoke<TasksResponse>("fetch_tasks", { refresh });
      setTasksData(res);
    } catch {
      // Snapshot listener / polling will surface connection errors if disconnected.
    } finally {
      setLoadingTasks(false);
    }
  }, []);

  const refreshRuntime = useCallback(async () => {
    if (!isTauriRuntime()) return;
    try {
      const rt = await invoke<ModelRuntimeResponse>("fetch_runtime_state");
      setRuntimeState(rt);
      const activeName = rt.state === "LOADED" ? rt.modelName : null;
      setModelsData((prev) => syncLoadedModelInCatalog(prev, activeName));
    } catch {
      // Ignore transient poll errors; /api/status handles disconnect state.
    }
  }, []);

  const refreshModels = useCallback(async (refresh = false) => {
    if (!isTauriRuntime()) return;
    setLoadingModels(true);
    setModelsError(null);
    try {
      const [modelsRes, tokenRes, rtRes] = await Promise.all([
        invoke<ModelsResponse>("fetch_models", { refresh }),
        invoke<HfTokenStatusResponse>("get_hf_token_status"),
        invoke<ModelRuntimeResponse>("fetch_runtime_state"),
      ]);
      setModelsData(modelsRes);
      setHfTokenConfigured(tokenRes.configured);
      setRuntimeState(rtRes);
    } catch (err) {
      setModelsError(String(err));
    } finally {
      setLoadingModels(false);
    }
  }, []);

  useEffect(() => {
    void loadSnapshot();
    void refreshCachedChats();
    if (!isTauriRuntime()) return;
    const unlistenState = listen<ConnectionSnapshot>(
      "connection-state-changed",
      (event) => {
        setSnapshot(event.payload);
      },
    );
    const unlistenSnapshot = listen<DownloadSnapshotEvent>(
      "downloads-snapshot",
      (event) => {
        setModelsData((prev) => {
          if (!prev) return prev;
          const byName = new Map(
            event.payload.models.map((item) => [item.modelName, item.downloadStatus]),
          );
          if (byName.size === 0) return prev;
          return {
            ...prev,
            models: prev.models.map((model) => {
              const patched = byName.get(model.name);
              return patched ? { ...model, downloadStatus: patched } : model;
            }),
          };
        });
      },
    );
    const unlistenProgress = listen<DownloadProgressEvent>(
      "download-progress",
      (event) => {
        const { modelName, downloadStatus } = event.payload;
        setModelsData((prev) => applyDownloadPatch(prev, modelName, downloadStatus));
        if (
          downloadStatus.status === "FAILED" &&
          downloadStatus.authError === "NEEDS_LICENSE_ACCEPTANCE" &&
          pendingLicenseCheckModelRef.current === modelName
        ) {
          pendingLicenseCheckModelRef.current = null;
          openModelLicensePage(modelName, undefined, downloadStatus.errorMessage);
        }
        if (
          downloadStatus.status === "SUCCEEDED" ||
          downloadStatus.status === "NOT_DOWNLOADED"
        ) {
          if (pendingLicenseCheckModelRef.current === modelName) {
            pendingLicenseCheckModelRef.current = null;
          }
          void invoke<ModelsResponse>("fetch_models", { refresh: false })
            .then((fresh) => setModelsData(fresh))
            .catch(() => {});
        }
      },
    );
    const unlistenChatStream = listen<ChatStreamUiEvent>(
      "chat-stream-event",
      (event) => {
        const payload = event.payload;
        if (payload.kind === "done") {
          console.debug("[chat-stream] completed", {
            streamId: payload.streamId,
            chatId: payload.info.chatId,
            durationMs: payload.info.durationMs,
            ttftMs: payload.info.ttftMs,
            chunkCount: payload.info.chunkCount,
            thermalStatus: payload.info.thermalStatus,
            availMemMb: payload.info.availMemMb,
            cancelled: payload.info.cancelled,
          });
        } else if (payload.kind === "error") {
          console.debug("[chat-stream] failed", {
            streamId: payload.streamId,
            error: payload.error,
            message: payload.message,
          });
        }

        const result = chatStore.handleStreamEvent(payload);
        if (result?.kind === "done") {
          void refreshRuntime();
          void syncChatsFromPhone();
          if (payload.kind === "done" && !payload.info.cancelled) {
            const finishedId = result.finishedChatId ?? payload.info.chatId;
            const chatTitle =
              chatStore.getSnapshot().chats.find((c) => c.id === finishedId)?.title ??
              "Chat";
            const collapsed = payload.info.finalResponse.replace(/\s+/g, " ").trim();
            const preview =
              collapsed.length > 120
                ? `${collapsed.slice(0, 117)}...`
                : collapsed || "Model response is ready.";
            void invoke("notify_response_ready", {
              title: `Response ready — ${chatTitle}`,
              body: preview,
            }).catch(() => {});
          }
        }
      },
    );
    return () => {
      void unlistenState.then((unlisten) => unlisten());
      void unlistenSnapshot.then((unlisten) => unlisten());
      void unlistenProgress.then((unlisten) => unlisten());
      void unlistenChatStream.then((unlisten) => unlisten());
    };
  }, [loadSnapshot, openModelLicensePage, refreshCachedChats, refreshRuntime, syncChatsFromPhone]);

  // Reset the "Always allow" checkbox whenever a new pairing request appears.
  const pendingRequestId = snapshot?.pendingPairing?.requestId ?? null;
  useEffect(() => {
    setAlwaysAllowChecked(false);
  }, [pendingRequestId]);

  // Sync tasks, models, and runtime state on connect; clear on disconnect; poll while paired.
  const phase = snapshot?.phase;
  useEffect(() => {
    if (!isTauriRuntime()) return;
    if (phase !== "connected") {
      setTasksData(null);
      setModelsData(null);
      setRuntimeState(null);
      setPendingRuntimeOp(null);
      setHfTokenConfigured(false);
      setModelsError(null);
      void refreshCachedChats();
      return;
    }

    void refreshTasks(false);
    void refreshModels(false);
    void syncChatsFromPhone();

    const timer = window.setInterval(() => {
      void invoke("fetch_device_status").catch(() => {
        // Backend updates snapshot on 401 or connection error.
      });
      void refreshRuntime();
    }, 5000);
    return () => window.clearInterval(timer);
  }, [phase, refreshTasks, refreshModels, refreshRuntime, refreshCachedChats, syncChatsFromPhone]);

  const handleRefreshAdb = async () => {
    if (!isTauriRuntime()) return;
    setBusyAction("refresh_adb");
    setUiError(null);
    try {
      const next = await invoke<ConnectionSnapshot>("refresh_adb");
      setSnapshot(next);
    } catch (err) {
      setUiError(String(err));
    } finally {
      setBusyAction(null);
    }
  };

  const handleRefreshStatus = async () => {
    if (!isTauriRuntime()) return;
    setBusyAction("refresh_status");
    setUiError(null);
    try {
      await invoke("fetch_device_status");
      await refreshRuntime();
    } catch (err) {
      setUiError(String(err));
    } finally {
      setBusyAction(null);
    }
  };

  const handlePairingResponse = async (allow: boolean, forceAlwaysAllow?: boolean) => {
    if (!snapshot?.pendingPairing || !isTauriRuntime()) return;
    setBusyAction(allow ? "allow" : "deny");
    setUiError(null);
    try {
      const next = await invoke<ConnectionSnapshot>("respond_to_pairing", {
        requestId: snapshot.pendingPairing.requestId,
        allow,
        alwaysAllow: allow ? (forceAlwaysAllow ?? alwaysAllowChecked) : false,
      });
      setSnapshot(next);
    } catch (err) {
      setUiError(String(err));
    } finally {
      setBusyAction(null);
    }
  };

  const handleDisconnect = async () => {
    if (!isTauriRuntime()) return;
    setBusyAction("disconnect");
    setUiError(null);
    try {
      const next = await invoke<ConnectionSnapshot>("disconnect_device");
      setSnapshot(next);
    } catch (err) {
      setUiError(String(err));
    } finally {
      setBusyAction(null);
    }
  };

  const handleForgetDevice = async (deviceId: string) => {
    if (!isTauriRuntime()) return;
    setBusyAction(`forget:${deviceId}`);
    setUiError(null);
    try {
      const next = await invoke<ConnectionSnapshot>("forget_trusted_device", {
        deviceId,
      });
      setSnapshot(next);
    } catch (err) {
      setUiError(String(err));
    } finally {
      setBusyAction(null);
    }
  };

  const handleSaveHfToken = async (token: string): Promise<boolean> => {
    if (!isTauriRuntime()) return false;
    setModelsError(null);
    try {
      const res = await invoke<HfTokenStatusResponse>("set_hf_token", { token });
      setHfTokenConfigured(res.configured);
      setModelsData((prev) => (prev ? { ...prev, hfTokenConfigured: res.configured } : prev));
      void refreshModels(false);
      return true;
    } catch (err) {
      setModelsError(String(err));
      return false;
    }
  };

  const handleClearHfToken = async (): Promise<boolean> => {
    if (!isTauriRuntime()) return false;
    setModelsError(null);
    try {
      const res = await invoke<HfTokenStatusResponse>("clear_hf_token");
      setHfTokenConfigured(res.configured);
      setModelsData((prev) => (prev ? { ...prev, hfTokenConfigured: res.configured } : prev));
      void refreshModels(false);
      return true;
    } catch (err) {
      setModelsError(String(err));
      return false;
    }
  };

  const handleStartDownload = async (modelName: string, taskId?: string) => {
    if (!isTauriRuntime()) return;
    setModelsError(null);
    pendingLicenseCheckModelRef.current = modelName;
    try {
      const res = await invoke<DownloadActionResponse>("start_model_download", {
        modelName,
        taskId: taskId ?? null,
      });
      setModelsData((prev) => applyDownloadPatch(prev, res.modelName, res.status));
      if (res.status.authError === "NEEDS_LICENSE_ACCEPTANCE") {
        pendingLicenseCheckModelRef.current = null;
        openModelLicensePage(modelName, taskId, res.status.errorMessage);
      }
    } catch (err) {
      const msg = String(err);
      if (msg.includes("NEEDS_LICENSE_ACCEPTANCE")) {
        pendingLicenseCheckModelRef.current = null;
        openModelLicensePage(modelName, taskId, msg);
      }
      setModelsError(msg);
    }
  };

  const handleCancelDownload = async (modelName: string) => {
    if (!isTauriRuntime()) return;
    setModelsError(null);
    try {
      const res = await invoke<DownloadActionResponse>("cancel_model_download", {
        modelName,
      });
      setModelsData((prev) => applyDownloadPatch(prev, res.modelName, res.status));
    } catch (err) {
      setModelsError(String(err));
    }
  };

  const handleDeleteModel = async (modelName: string) => {
    if (!isTauriRuntime()) return;
    setModelsError(null);
    try {
      const res = await invoke<DeleteModelResponse>("delete_downloaded_model", {
        modelName,
      });
      setModelsData((prev) => applyDownloadPatch(prev, res.modelName, res.status));
      void refreshModels(false);
    } catch (err) {
      setModelsError(String(err));
    }
  };

  const handleLoadModel = async (
    modelName: string,
    taskId?: string,
    force = false,
    maxTokens?: number | null,
  ): Promise<boolean> => {
    if (!isTauriRuntime()) return false;
    setModelsError(null);
    setModelsWarnings([]);
    setForceableLoadAttempt(null);
    setPendingRuntimeOp({ type: "load", modelName });
    try {
      const res = await invoke<LoadModelResponse>("load_model", {
        modelName,
        taskId: taskId ?? null,
        forceUnloadExisting: true,
        maxTokens: maxTokens ?? null,
        force,
      });
      setRuntimeState(res.runtime);
      const nextWarnings =
        res.warnings && res.warnings.length > 0
          ? res.warnings
          : res.warning
            ? [res.warning]
            : [];
      setModelsWarnings(nextWarnings);
      const activeName = res.loaded ? res.runtime.modelName : null;
      setModelsData((prev) => syncLoadedModelInCatalog(prev, activeName));
      return true;
    } catch (err) {
      const errStr = String(err);
      setModelsError(errStr);
      if (errStr.includes("(insufficient_ram)")) {
        setForceableLoadAttempt({ modelName, taskId, maxTokens });
      }
      await refreshRuntime();
      return false;
    } finally {
      setPendingRuntimeOp(null);
    }
  };

  const handleUnloadModel = async () => {
    if (!isTauriRuntime()) return;
    setModelsError(null);
    setModelsWarnings([]);
    setPendingRuntimeOp({ type: "unload", modelName: runtimeState?.modelName ?? undefined });
    try {
      const res = await invoke<UnloadModelResponse>("unload_model");
      setRuntimeState(res.runtime);
      const activeName = res.runtime.state === "LOADED" ? res.runtime.modelName : null;
      setModelsData((prev) => syncLoadedModelInCatalog(prev, activeName));
    } catch (err) {
      setModelsError(String(err));
      await refreshRuntime();
    } finally {
      setPendingRuntimeOp(null);
    }
  };

  const cancelActiveAnimations = useCallback(() => {
    for (const anim of activeAnimationsRef.current) {
      anim.cancel();
    }
    activeAnimationsRef.current = [];
  }, []);

  const navigateToScreen = useCallback(
    (
      nextScreen: ScreenId,
      options?: {
        taskId?: string;
        sourceEl?: HTMLElement | null;
        fromBackToHome?: boolean;
      },
    ) => {
      cancelActiveAnimations();
      setFlipGhostMeta(null);

      if (options?.taskId) {
        const rect = options.sourceEl?.getBoundingClientRect() ?? null;
        const cardKey =
          options.sourceEl?.getAttribute("data-task-card-key") || options.taskId;
        if (rect) {
          lastOpenedCardRef.current = {
            cardKey,
            taskId: options.taskId,
            rect,
          };
          pendingTransitionRef.current = {
            kind: "flip-open",
            sourceRect: rect,
            taskId: options.taskId,
            cardKey,
          };
          setFlipGhostMeta({ taskId: options.taskId, rect });
        } else {
          pendingTransitionRef.current = { kind: "slide", direction: 1 };
        }
        setHomeAnimationEnabled(false);
        setOpenedFromTaskId(options.taskId);
        setActiveScreen("models");
        return;
      }

      if (options?.fromBackToHome) {
        const fromRect = stageRef.current?.getBoundingClientRect() ?? null;
        const lastCard = lastOpenedCardRef.current;
        setHomeAnimationEnabled(false);
        setOpenedFromTaskId(null);
        setActiveScreen("home");
        if (fromRect && lastCard) {
          pendingTransitionRef.current = {
            kind: "flip-close",
            fromRect,
            taskId: lastCard.taskId,
            cardKey: lastCard.cardKey,
          };
          setFlipGhostMeta({ taskId: lastCard.taskId, rect: fromRect });
        } else {
          pendingTransitionRef.current = { kind: "slide", direction: -1 };
        }
        return;
      }

      if (nextScreen === activeScreen && !openedFromTaskId) {
        return;
      }
      if (activeScreen === "home") {
        setHomeAnimationEnabled(false);
      }
      if (nextScreen !== "models") {
        setOpenedFromTaskId(null);
      }
      if (nextScreen === "models") {
        setOpenedFromTaskId(null);
      }
      const direction =
        SCREEN_ORDER[nextScreen] >= SCREEN_ORDER[activeScreen] ? 1 : -1;
      pendingTransitionRef.current = { kind: "slide", direction };
      setActiveScreen(nextScreen);
    },
    [activeScreen, cancelActiveAnimations, openedFromTaskId],
  );

  useEffect(() => {
    if (activeScreen !== "home" || showSplash || !homeAnimationEnabled) return;
    const timer = window.setTimeout(() => {
      setHomeAnimationEnabled(false);
    }, 1800);
    return () => window.clearTimeout(timer);
  }, [activeScreen, showSplash, homeAnimationEnabled]);

  useLayoutEffect(() => {
    const transition = pendingTransitionRef.current;
    pendingTransitionRef.current = null;
    if (!transition) return;

    if (prefersReducedMotion()) {
      setFlipGhostMeta(null);
      return;
    }

    const stageEl = stageRef.current;
    if (!stageEl || typeof stageEl.animate !== "function") {
      setFlipGhostMeta(null);
      return;
    }

    cancelActiveAnimations();
    const anims: Animation[] = [];

    if (transition.kind === "slide") {
      const slideAnim = stageEl.animate(
        [
          {
            opacity: 0,
            transform: `translate3d(${transition.direction * 36}px, 0, 0)`,
          },
          { opacity: 1, transform: "translate3d(0, 0, 0)" },
        ],
        {
          duration: ANDROID_NAV_DURATION_MS,
          easing: ANDROID_EASE_OUT_EXPO,
          fill: "both",
        },
      );
      anims.push(slideAnim);
    } else if (transition.kind === "flip-open") {
      const destRect = stageEl.getBoundingClientRect();
      const src = transition.sourceRect;
      const sx = destRect.width > 0 ? Math.max(0.15, src.width / destRect.width) : 1;
      const sy = destRect.height > 0 ? Math.max(0.15, src.height / destRect.height) : 1;
      const dx = src.left - destRect.left;
      const dy = src.top - destRect.top;

      const stageAnim = stageEl.animate(
        [
          {
            transformOrigin: "top left",
            transform: `translate3d(${dx}px, ${dy}px, 0) scale(${sx}, ${sy})`,
            opacity: 0.72,
          },
          {
            transformOrigin: "top left",
            transform: "translate3d(0, 0, 0) scale(1, 1)",
            opacity: 1,
          },
        ],
        {
          duration: ANDROID_NAV_DURATION_MS,
          easing: ANDROID_EASE_OUT_EXPO,
          fill: "both",
        },
      );
      anims.push(stageAnim);

      const ghostEl = ghostRef.current;
      if (ghostEl && typeof ghostEl.animate === "function") {
        const gdx = destRect.left - src.left;
        const gdy = destRect.top - src.top;
        const gsx = src.width > 0 ? destRect.width / src.width : 1;
        const gsy = src.height > 0 ? destRect.height / src.height : 1;
        const ghostAnim = ghostEl.animate(
          [
            {
              transform: "translate3d(0, 0, 0) scale(1, 1)",
              opacity: 0.96,
              borderRadius: "24px",
            },
            {
              transform: `translate3d(${gdx}px, ${gdy}px, 0) scale(${gsx}, ${gsy})`,
              opacity: 0,
              borderRadius: "16px",
            },
          ],
          {
            duration: ANDROID_NAV_DURATION_MS,
            easing: ANDROID_EASE_OUT_EXPO,
            fill: "forwards",
          },
        );
        ghostAnim.onfinish = () => setFlipGhostMeta(null);
        ghostAnim.oncancel = () => setFlipGhostMeta(null);
        anims.push(ghostAnim);
      } else {
        stageAnim.onfinish = () => setFlipGhostMeta(null);
      }
    } else if (transition.kind === "flip-close") {
      const targetCard =
        stageEl.querySelector<HTMLElement>(
          `[data-task-card-key="${transition.cardKey}"]`,
        ) ||
        stageEl.querySelector<HTMLElement>(
          `[data-task-card-id="${transition.taskId}"]`,
        );
      const destRect = targetCard?.getBoundingClientRect() ?? lastOpenedCardRef.current?.rect;
      const fromRect = transition.fromRect;

      const stageAnim = stageEl.animate(
        [{ opacity: 0.55 }, { opacity: 1 }],
        {
          duration: 420,
          easing: ANDROID_EASE_OUT_EXPO,
          fill: "both",
        },
      );
      anims.push(stageAnim);

      const ghostEl = ghostRef.current;
      if (ghostEl && destRect && typeof ghostEl.animate === "function") {
        const dx = destRect.left - fromRect.left;
        const dy = destRect.top - fromRect.top;
        const sx = fromRect.width > 0 ? destRect.width / fromRect.width : 0.3;
        const sy = fromRect.height > 0 ? destRect.height / fromRect.height : 0.3;
        const ghostAnim = ghostEl.animate(
          [
            {
              transform: "translate3d(0, 0, 0) scale(1, 1)",
              opacity: 0.92,
              borderRadius: "16px",
            },
            {
              transform: `translate3d(${dx}px, ${dy}px, 0) scale(${sx}, ${sy})`,
              opacity: 0,
              borderRadius: "24px",
            },
          ],
          {
            duration: ANDROID_NAV_DURATION_MS,
            easing: ANDROID_EASE_OUT_EXPO,
            fill: "forwards",
          },
        );
        ghostAnim.onfinish = () => setFlipGhostMeta(null);
        ghostAnim.oncancel = () => setFlipGhostMeta(null);
        anims.push(ghostAnim);
      } else {
        setFlipGhostMeta(null);
      }
    }

    activeAnimationsRef.current = anims;
  }, [activeScreen, openedFromTaskId, cancelActiveAnimations]);

  const currentPhase: ConnectionPhase = snapshot?.phase ?? "waiting_for_device";
  const topChipVariant =
    currentPhase === "connected"
      ? "ok"
      : currentPhase === "adb_missing" || currentPhase === "stale_token"
        ? "err"
        : "warn";

  return (
    <div className={`app-shell ${activeScreen === "chat" ? "chat-mode" : ""}`}>
      {showSplash && <SplashOverlay onComplete={() => setShowSplash(false)} />}
      <header className="top-app-bar">
        <div className="topbar-left">
          <button
            type="button"
            className="icon-btn"
            onClick={() => setDrawerExpanded((v) => !v)}
            aria-label={drawerExpanded ? "Collapse navigation drawer" : "Expand navigation drawer"}
            aria-expanded={drawerExpanded}
          >
            <Menu size={22} />
          </button>

          <div className="topbar-brand">
            <EdgeLinkLogoMark size={22} />
            <span className="topbar-title">EdgeLink</span>
          </div>
        </div>

        <div className="topbar-right">
          <button
            type="button"
            className="icon-btn theme-toggle-btn"
            data-tooltip={effectiveIsDark ? "Switch to light theme" : "Switch to dark theme"}
            data-tooltip-suppressed={suppressThemeTooltip ? "true" : "false"}
            onClick={(event) => {
              setSuppressThemeTooltip(true);
              event.currentTarget.blur();
              setThemeOverride(effectiveIsDark ? "light" : "dark");
            }}
            onMouseLeave={() => setSuppressThemeTooltip(false)}
            aria-label={effectiveIsDark ? "Switch to light theme" : "Switch to dark theme"}
          >
            {effectiveIsDark ? <Sun size={18} /> : <Moon size={18} />}
          </button>
          <span className={`status-chip ${topChipVariant}`}>
            <span className="status-dot" />
            {PHASE_LABELS[currentPhase]}
          </span>
        </div>
      </header>

      <div className="shell-body">
        <aside
          className={`nav-rail ${drawerExpanded ? "expanded" : ""}`}
          aria-label="Primary navigation"
        >
          <nav className="nav-rail-list">
            <button
              type="button"
              className={`nav-pill ${activeScreen === "connection" ? "active" : ""}`}
              onClick={() => navigateToScreen("connection")}
              aria-current={activeScreen === "connection" ? "page" : undefined}
            >
              <Usb size={18} />
              <span>Connection</span>
            </button>

            <button
              type="button"
              className={`nav-pill ${activeScreen === "home" ? "active" : ""}`}
              onClick={() => navigateToScreen("home")}
              aria-current={activeScreen === "home" ? "page" : undefined}
            >
              <Home size={18} />
              <span>Home</span>
            </button>

            <button
              type="button"
              className={`nav-pill ${activeScreen === "models" ? "active" : ""}`}
              onClick={() => navigateToScreen("models")}
              aria-current={activeScreen === "models" ? "page" : undefined}
            >
              <HardDrive size={18} />
              <span>Models</span>
            </button>

            <button
              type="button"
              className={`nav-pill ${activeScreen === "chat" ? "active" : ""}`}
              onClick={() => navigateToScreen("chat")}
              aria-current={activeScreen === "chat" ? "page" : undefined}
            >
              <MessageSquare size={18} />
              <span>Chat</span>
            </button>

            <button
              type="button"
              className={`nav-pill ${activeScreen === "about" ? "active" : ""}`}
              onClick={() => navigateToScreen("about")}
              aria-current={activeScreen === "about" ? "page" : undefined}
            >
              <Info size={18} />
              <span>About</span>
            </button>
          </nav>
        </aside>

        <main className={`main-scroll ${activeScreen === "chat" ? "chat-scroll-lock" : ""}`}>
          <div className="screen-stage-wrap">
            <div ref={stageRef} className="screen-transition-stage">
              {activeScreen === "connection" && (
                <ConnectionScreen
                  snapshot={snapshot}
                  busyAction={busyAction}
                  uiError={uiError}
                  alwaysAllowChecked={alwaysAllowChecked}
                  onAlwaysAllowChange={setAlwaysAllowChecked}
                  onRefreshAdb={handleRefreshAdb}
                  onRefreshStatus={handleRefreshStatus}
                  onDisconnect={handleDisconnect}
                  onPairingResponse={handlePairingResponse}
                  onForgetDevice={handleForgetDevice}
                />
              )}
              {activeScreen === "home" && (
                <HomeScreen
                  snapshot={snapshot}
                  tasksData={tasksData}
                  loadingTasks={loadingTasks}
                  enableAnimation={homeAnimationEnabled}
                  onRefreshTasks={() => void refreshTasks(true)}
                  onSelectSupportedTask={(taskId, sourceEl) =>
                    navigateToScreen("models", { taskId, sourceEl })
                  }
                />
              )}
              {activeScreen === "models" && (
                <ModelsScreen
                  snapshot={snapshot}
                  modelsData={modelsData}
                  runtimeState={runtimeState}
                  pendingRuntimeOp={pendingRuntimeOp}
                  hfTokenConfigured={hfTokenConfigured}
                  loadingModels={loadingModels}
                  actionError={modelsError}
                  runtimeWarnings={modelsWarnings}
                  openedFromTaskId={openedFromTaskId}
                  onBackToHome={() =>
                    navigateToScreen("home", { fromBackToHome: true })
                  }
                  onOpenChat={() => navigateToScreen("chat")}
                  forceableLoadAttempt={forceableLoadAttempt}
                  licensePrompt={licensePrompt}
                  onDismissLicensePrompt={() => setLicensePrompt(null)}
                  onOpenExternalUrl={(url) => void invoke("open_external_url", { url }).catch((err) => setModelsError(String(err)))}
                  onOpenModelLicensePage={(modelName, taskId, msg) =>
                    openModelLicensePage(modelName, taskId, msg)
                  }
                  onRefreshModels={refreshModels}
                  onSaveHfToken={handleSaveHfToken}
                  onClearHfToken={handleClearHfToken}
                  onStartDownload={handleStartDownload}
                  onCancelDownload={handleCancelDownload}
                  onDeleteModel={handleDeleteModel}
                  onLoadModel={handleLoadModel}
                  onUnloadModel={handleUnloadModel}
                />
              )}
              {activeScreen === "chat" && (
                <ChatScreen
                  snapshot={snapshot}
                  runtimeState={runtimeState}
                  pendingRuntimeOp={pendingRuntimeOp}
                  onRefreshCachedChats={refreshCachedChats}
                  onSyncChats={syncChatsFromPhone}
                  onNavigateToModels={() => navigateToScreen("models")}
                  onRefreshRuntime={refreshRuntime}
                  onLoadChatModel={(modelName, taskId, nextMaxTokens) =>
                    handleLoadModel(modelName, taskId, false, nextMaxTokens)
                  }
                  onReloadModelWithMaxTokens={async (nextMaxTokens) => {
                    if (!runtimeState?.modelName) return false;
                    return handleLoadModel(
                      runtimeState.modelName,
                      runtimeState.taskId ?? undefined,
                      false,
                      nextMaxTokens,
                    );
                  }}
                />
              )}
              {activeScreen === "about" && <AboutScreen />}
            </div>
            {flipGhostMeta && (
              <div
                ref={ghostRef}
                className="flip-container-ghost"
                style={{
                  left: `${flipGhostMeta.rect.left}px`,
                  top: `${flipGhostMeta.rect.top}px`,
                  width: `${flipGhostMeta.rect.width}px`,
                  height: `${flipGhostMeta.rect.height}px`,
                }}
                aria-hidden="true"
              />
            )}
          </div>
        </main>
      </div>
    </div>
  );
}
