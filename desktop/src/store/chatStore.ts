import { useSyncExternalStore } from "react";
import type { GenerationStage } from "../components/GeneratingDots";
import type {
  ChatDetailResponse,
  ChatRecordDto,
  ChatStreamUiEvent,
  ChatSummaryDto,
} from "../types";
import { extractThinkingAndCleanText } from "../utils/markdown";

export interface ChatInlineError {
  title: string;
  message: string;
  retryPrompt: string;
}

export interface ChatMessageItem {
  id: string;
  side: "user" | "agent";
  text: string;
  thinking?: string;
  streaming?: boolean;
  streamStage?: GenerationStage;
  stopped?: boolean;
  revealNew?: boolean;
  durationMs?: number;
  ttftMs?: number | null;
  error?: ChatInlineError;
}

export interface ActiveStreamState {
  streamId: string;
  chatKey: string;
  chatId: string | null;
  assistantMsgId: string;
  prompt: string;
  hasFirstChunk: boolean;
  textBuffer: string;
  thinkingBuffer: string;
}

export interface ChatSettingsState {
  temperature: number;
  topK: number;
  topP: number;
  maxTokens: number;
  systemInstruction: string;
  enableThinking: boolean;
  showSettings: boolean;
}

export interface ChatStoreState {
  chats: ChatSummaryDto[];
  activeChatId: string | null;
  draftMessages: ChatMessageItem[];
  messagesByChatId: Record<string, ChatMessageItem[]>;
  draftsByChatKey: Record<string, string>;
  restoredChatModelId: string | null;
  restoredChatTaskId: string | null;
  activeStream: ActiveStreamState | null;
  isStopping: boolean;
  isResetting: boolean;
  loadingChatDetail: boolean;
  searchQuery: string;
  searchResults: ChatSummaryDto[] | null;
  chatError: string | null;
  chatNotice: string | null;
  settings: ChatSettingsState;
}

const DRAFT_KEY = "__draft__";
const MAX_TITLE_CHARS = 40;
const MAX_PREVIEW_CHARS = 120;

export function deriveChatTitle(firstPrompt: string): string {
  const collapsed = firstPrompt.replace(/\s+/g, " ").trim();
  if (!collapsed) return "New chat";
  if (collapsed.length <= MAX_TITLE_CHARS) return collapsed;
  return `${collapsed.slice(0, MAX_TITLE_CHARS - 1).trimEnd()}…`;
}

export function trimChatPreview(text: string): string {
  const collapsed = text.replace(/\s+/g, " ").trim();
  if (collapsed.length <= MAX_PREVIEW_CHARS) return collapsed;
  return `${collapsed.slice(0, MAX_PREVIEW_CHARS - 1).trimEnd()}…`;
}

export function classifyChatError(rawMessage: string, retryPrompt: string): ChatInlineError {
  const lower = rawMessage.toLowerCase();
  if (lower.includes("401") || lower.includes("unauthorized") || lower.includes("stale") || lower.includes("expired")) {
    return {
      title: "Session expired",
      message: rawMessage || "Re-pair your phone on the Connection tab, then retry.",
      retryPrompt,
    };
  }
  if (
    lower.includes("507") ||
    lower.includes("insufficient_ram") ||
    lower.includes("insufficient memory") ||
    lower.includes("out of memory")
  ) {
    return {
      title: "Insufficient memory on phone",
      message: rawMessage,
      retryPrompt,
    };
  }
  if (lower.includes("503") || lower.includes("thermal")) {
    return {
      title: "Device thermally throttled",
      message: rawMessage,
      retryPrompt,
    };
  }
  if (
    lower.includes("failed to reach") ||
    lower.includes("not paired") ||
    lower.includes("disconnected") ||
    lower.includes("stream ended before completion")
  ) {
    return {
      title: "Phone disconnected",
      message: rawMessage || "Check the USB cable and pairing status on the Connection tab.",
      retryPrompt,
    };
  }
  if (lower.includes("oom") || lower.includes("no model")) {
    return {
      title: "Model runtime error",
      message: rawMessage,
      retryPrompt,
    };
  }
  return {
    title: "Generation failed",
    message: rawMessage || "Phone returned an error during generation.",
    retryPrompt,
  };
}

export function makeChatUuid(): string {
  if (typeof crypto !== "undefined" && typeof crypto.randomUUID === "function") {
    return crypto.randomUUID();
  }
  return `chat-${Date.now()}-${Math.random().toString(16).slice(2, 10)}`;
}

export function makeStreamId(): string {
  if (typeof crypto !== "undefined" && typeof crypto.randomUUID === "function") {
    return crypto.randomUUID();
  }
  return `stream-${Date.now()}-${Math.random().toString(16).slice(2, 10)}`;
}

/**
 * Upserts a single local/active chat summary into `existing` without removing any other
 * conversations, sorted newest-first.
 */
export function upsertChat(
  existing: ChatSummaryDto[],
  chat: ChatSummaryDto,
): ChatSummaryDto[] {
  const byId = new Map<string, ChatSummaryDto>();
  for (const item of existing) {
    byId.set(item.id, item);
  }
  byId.set(chat.id, chat);
  return Array.from(byId.values()).sort((a, b) => {
    if (b.updatedAt !== a.updatedAt) return b.updatedAt - a.updatedAt;
    return b.createdAt - a.createdAt;
  });
}

/**
 * Merges an authoritative full chat list from the phone (or full disk cache) with in-memory
 * conversations by `id`, pruning remote deletions while preserving pending local/active chats.
 */
export function mergeFullList(
  existing: ChatSummaryDto[],
  incoming: ChatSummaryDto[],
  pendingLocalIds?: ReadonlySet<string>,
  preserveActiveId?: string | null,
): ChatSummaryDto[] {
  const byId = new Map<string, ChatSummaryDto>();

  for (const chat of incoming) {
    byId.set(chat.id, chat);
  }

  for (const local of existing) {
    const remote = byId.get(local.id);
    if (!remote) {
      if (pendingLocalIds?.has(local.id) || (preserveActiveId && local.id === preserveActiveId)) {
        byId.set(local.id, local);
      }
      continue;
    }

    const localNewer = local.updatedAt > remote.updatedAt;
    const useLocalTitle =
      localNewer ||
      ((remote.title === "New chat" || !remote.title.trim()) &&
        local.title.trim().length > 0 &&
        local.title !== "New chat");
    const useLocalPreview =
      !remote.lastMessagePreview.trim() && local.lastMessagePreview.trim().length > 0;

    byId.set(local.id, {
      ...remote,
      title: useLocalTitle ? local.title : remote.title,
      pinned: localNewer ? local.pinned : remote.pinned,
      lastMessagePreview: useLocalPreview
        ? local.lastMessagePreview
        : remote.lastMessagePreview,
      messageCount: Math.max(remote.messageCount, local.messageCount),
      updatedAt: Math.max(remote.updatedAt, local.updatedAt),
    });
  }

  return Array.from(byId.values()).sort((a, b) => {
    if (b.updatedAt !== a.updatedAt) return b.updatedAt - a.updatedAt;
    return b.createdAt - a.createdAt;
  });
}

function initialSettings(): ChatSettingsState {
  return {
    temperature: 0.8,
    topK: 40,
    topP: 0.95,
    maxTokens: 1024,
    systemInstruction: "",
    enableThinking: false,
    showSettings: false,
  };
}

function createInitialState(): ChatStoreState {
  return {
    chats: [],
    activeChatId: null,
    draftMessages: [],
    messagesByChatId: {},
    draftsByChatKey: {},
    restoredChatModelId: null,
    restoredChatTaskId: null,
    activeStream: null,
    isStopping: false,
    isResetting: false,
    loadingChatDetail: false,
    searchQuery: "",
    searchResults: null,
    chatError: null,
    chatNotice: null,
    settings: initialSettings(),
  };
}

export class ChatStore {
  private state: ChatStoreState = createInitialState();
  private listeners = new Set<() => void>();
  private pendingLocalIds = new Set<string>();
  private lastLoadedMaxTokens: number | null = null;

  subscribe = (listener: () => void): (() => void) => {
    this.listeners.add(listener);
    return () => {
      this.listeners.delete(listener);
    };
  };

  getSnapshot = (): ChatStoreState => this.state;

  private setState(updater: (prev: ChatStoreState) => ChatStoreState): void {
    const next = updater(this.state);
    if (next !== this.state) {
      this.state = next;
      for (const listener of this.listeners) {
        listener();
      }
    }
  }

  resetForTest(): void {
    this.pendingLocalIds.clear();
    this.lastLoadedMaxTokens = null;
    this.state = createInitialState();
    for (const listener of this.listeners) {
      listener();
    }
  }

  getActiveMessages(): ChatMessageItem[] {
    if (this.state.activeChatId) {
      return this.state.messagesByChatId[this.state.activeChatId] ?? [];
    }
    return this.state.draftMessages;
  }

  getActiveDraft(): string {
    const key = this.state.activeChatId ?? DRAFT_KEY;
    return this.state.draftsByChatKey[key] ?? "";
  }

  setDraft(value: string): void {
    const key = this.state.activeChatId ?? DRAFT_KEY;
    this.setState((prev) => ({
      ...prev,
      draftsByChatKey: { ...prev.draftsByChatKey, [key]: value },
    }));
  }

  setSearchQuery(query: string): void {
    this.setState((prev) => ({
      ...prev,
      searchQuery: query,
      searchResults: query.trim() ? prev.searchResults : null,
    }));
  }

  setSearchResults(results: ChatSummaryDto[] | null): void {
    this.setState((prev) => ({ ...prev, searchResults: results }));
  }

  setChatError(error: string | null): void {
    this.setState((prev) => ({ ...prev, chatError: error }));
  }

  setChatNotice(notice: string | null): void {
    this.setState((prev) => ({ ...prev, chatNotice: notice }));
  }

  setShowSettings(updater: boolean | ((prev: boolean) => boolean)): void {
    this.setState((prev) => ({
      ...prev,
      settings: {
        ...prev.settings,
        showSettings:
          typeof updater === "function" ? updater(prev.settings.showSettings) : updater,
      },
    }));
  }

  updateSettings(patch: Partial<ChatSettingsState>): void {
    this.setState((prev) => ({
      ...prev,
      settings: { ...prev.settings, ...patch },
    }));
  }

  syncRuntimeMaxTokens(
    runtimeStateValue: string | undefined,
    runtimeMaxTokens: number | null | undefined,
    recommendedMaxTokens: number,
  ): void {
    if (runtimeStateValue === "LOADED" && runtimeMaxTokens != null) {
      if (this.lastLoadedMaxTokens !== runtimeMaxTokens) {
        this.lastLoadedMaxTokens = runtimeMaxTokens;
        this.updateSettings({ maxTokens: runtimeMaxTokens });
      }
    } else if (runtimeStateValue !== "LOADED") {
      if (this.lastLoadedMaxTokens !== null || this.state.settings.maxTokens !== recommendedMaxTokens) {
        this.lastLoadedMaxTokens = null;
        this.updateSettings({ maxTokens: recommendedMaxTokens });
      }
    }
  }

  applyCachedChats(cached: ChatSummaryDto[]): void {
    this.setState((prev) => {
      const merged = mergeFullList(
        prev.chats,
        cached,
        this.pendingLocalIds,
        prev.activeChatId,
      );
      return { ...prev, chats: merged };
    });
  }

  applyPhoneSyncedChats(synced: ChatSummaryDto[]): void {
    const syncedIds = new Set(synced.map((c) => c.id));
    for (const id of syncedIds) {
      this.pendingLocalIds.delete(id);
    }
    this.setState((prev) => {
      const activeKeepId = prev.activeStream?.chatId ?? prev.activeStream?.chatKey ?? prev.activeChatId;
      const merged = mergeFullList(prev.chats, synced, this.pendingLocalIds, activeKeepId);
      return { ...prev, chats: merged };
    });
  }

  /**
   * Starts a new user turn immediately in global state:
   * - Creates an optimistic UUID conversation if `activeChatId` is null so it appears
   *   in the "Recent" sidebar immediately.
   * - Appends the user prompt + streaming assistant placeholder.
   * - Registers `activeStream` so switching screens never drops events.
   */
  beginNewTurn(params: {
    prompt: string;
    modelId: string;
    taskId: string;
    nowMs?: number;
  }): { chatId: string; streamId: string; assistantMsgId: string } {
    const now = params.nowMs ?? Date.now();
    const resolvedChatId = this.state.activeChatId ?? makeChatUuid();
    const streamId = makeStreamId();
    const userMsgId = `u-${now}`;
    const assistantMsgId = `a-${now + 1}`;

    this.pendingLocalIds.add(resolvedChatId);

    this.setState((prev) => {
      const existingMsgs = prev.activeChatId
        ? prev.messagesByChatId[prev.activeChatId] ?? []
        : prev.draftMessages;
      const nextMsgs: ChatMessageItem[] = [
        ...existingMsgs,
        { id: userMsgId, side: "user", text: params.prompt },
        {
          id: assistantMsgId,
          side: "agent",
          text: "",
          streaming: true,
          streamStage: "waiting",
        },
      ];

      const existingSummary = prev.chats.find((c) => c.id === resolvedChatId);
      const nextTitle =
        existingSummary && existingSummary.title && existingSummary.title !== "New chat"
          ? existingSummary.title
          : deriveChatTitle(params.prompt);

      const updatedSummary: ChatSummaryDto = existingSummary
        ? {
            ...existingSummary,
            title: nextTitle,
            modelId: params.modelId || existingSummary.modelId,
            taskId: params.taskId || existingSummary.taskId,
            updatedAt: Math.max(now, existingSummary.updatedAt),
            lastMessagePreview: trimChatPreview(params.prompt),
            messageCount: nextMsgs.length,
          }
        : {
            id: resolvedChatId,
            title: nextTitle,
            modelId: params.modelId,
            taskId: params.taskId,
            systemPrompt: prev.settings.systemInstruction.trim(),
            settings: {
              temperature: prev.settings.temperature,
              topK: prev.settings.topK,
              topP: prev.settings.topP,
              maxTokens: prev.settings.maxTokens,
            },
            createdAt: now,
            updatedAt: now,
            pinned: false,
            lastMessagePreview: trimChatPreview(params.prompt),
            messageCount: nextMsgs.length,
          };

      const nextChats = upsertChat(prev.chats, updatedSummary);

      const nextDrafts = { ...prev.draftsByChatKey };
      delete nextDrafts[DRAFT_KEY];
      nextDrafts[resolvedChatId] = "";

      return {
        ...prev,
        chats: nextChats,
        activeChatId: resolvedChatId,
        draftMessages: [],
        messagesByChatId: {
          ...prev.messagesByChatId,
          [resolvedChatId]: nextMsgs,
        },
        draftsByChatKey: nextDrafts,
        restoredChatModelId: params.modelId || prev.restoredChatModelId,
        restoredChatTaskId: params.taskId || prev.restoredChatTaskId,
        chatError: null,
        chatNotice: null,
        isStopping: false,
        activeStream: {
          streamId,
          chatKey: resolvedChatId,
          chatId: resolvedChatId,
          assistantMsgId,
          prompt: params.prompt,
          hasFirstChunk: false,
          textBuffer: "",
          thinkingBuffer: "",
        },
      };
    });

    return { chatId: resolvedChatId, streamId, assistantMsgId };
  }

  prepareRetryTurn(params: {
    assistantMsgId: string;
    prompt: string;
    nowMs?: number;
  }): { chatId: string | null; streamId: string } {
    const streamId = makeStreamId();
    const chatKey = this.state.activeChatId ?? DRAFT_KEY;
    const now = params.nowMs ?? Date.now();

    this.setState((prev) => {
      const targetMessages = prev.activeChatId
        ? prev.messagesByChatId[prev.activeChatId] ?? []
        : prev.draftMessages;
      const nextMsgs = targetMessages.map((m) =>
        m.id === params.assistantMsgId
          ? {
              ...m,
              text: "",
              thinking: undefined,
              streaming: true,
              streamStage: "waiting" as const,
              stopped: false,
              revealNew: false,
              error: undefined,
            }
          : m,
      );

      const nextChats = prev.activeChatId
        ? prev.chats.map((c) =>
            c.id === prev.activeChatId
              ? { ...c, updatedAt: Math.max(now, c.updatedAt) }
              : c,
          )
        : prev.chats;

      return {
        ...prev,
        chats: nextChats,
        draftMessages: prev.activeChatId ? prev.draftMessages : nextMsgs,
        messagesByChatId: prev.activeChatId
          ? { ...prev.messagesByChatId, [prev.activeChatId]: nextMsgs }
          : prev.messagesByChatId,
        chatError: null,
        isStopping: false,
        activeStream: {
          streamId,
          chatKey,
          chatId: prev.activeChatId,
          assistantMsgId: params.assistantMsgId,
          prompt: params.prompt,
          hasFirstChunk: false,
          textBuffer: "",
          thinkingBuffer: "",
        },
      };
    });

    return { chatId: this.state.activeChatId, streamId };
  }

  failStreamPreflight(streamId: string, errorMessage: string): void {
    const active = this.state.activeStream;
    if (!active || active.streamId !== streamId) return;

    this.setState((prev) => {
      const current = prev.activeStream;
      if (!current || current.streamId !== streamId) return prev;
      const targetId = current.chatId;
      const msgs = targetId
        ? prev.messagesByChatId[targetId] ?? []
        : prev.draftMessages;
      const nextMsgs = msgs.map((m) =>
        m.id === current.assistantMsgId
          ? {
              ...m,
              streaming: false,
              streamStage: undefined,
              error: classifyChatError(errorMessage, current.prompt),
            }
          : m,
      );
      return {
        ...prev,
        draftMessages: targetId ? prev.draftMessages : nextMsgs,
        messagesByChatId: targetId
          ? { ...prev.messagesByChatId, [targetId]: nextMsgs }
          : prev.messagesByChatId,
        activeStream: null,
        isStopping: false,
      };
    });
  }

  setStopping(stopping: boolean): void {
    this.setState((prev) => ({ ...prev, isStopping: stopping }));
  }

  setResetting(resetting: boolean): void {
    this.setState((prev) => ({ ...prev, isResetting: resetting }));
  }

  setLoadingChatDetail(loading: boolean): void {
    this.setState((prev) => ({ ...prev, loadingChatDetail: loading }));
  }

  handleStreamEvent(
    payload: ChatStreamUiEvent,
    nowMs: number = Date.now(),
  ): { finishedChatId?: string; kind: ChatStreamUiEvent["kind"] } | null {
    const active = this.state.activeStream;
    if (!active || payload.streamId !== active.streamId) {
      return null;
    }

    if (payload.kind === "start") {
      const serverChatId = payload.info.chatId || active.chatId || active.chatKey;
      if (serverChatId && serverChatId !== DRAFT_KEY) {
        this.pendingLocalIds.add(serverChatId);
      }
      this.setState((prev) => {
        const cur = prev.activeStream;
        if (!cur || cur.streamId !== payload.streamId) return prev;
        const oldKey = cur.chatKey;
        const oldMsgs =
          oldKey === DRAFT_KEY ? prev.draftMessages : prev.messagesByChatId[oldKey] ?? [];
        const nextMessagesByChat = { ...prev.messagesByChatId };
        if (oldKey !== serverChatId && oldKey !== DRAFT_KEY) {
          delete nextMessagesByChat[oldKey];
        }
        nextMessagesByChat[serverChatId] = oldMsgs;

        let nextChats = prev.chats;
        if (oldKey !== serverChatId) {
          nextChats = prev.chats.filter((c) => c.id !== oldKey || c.id === serverChatId);
        }
        if (!nextChats.some((c) => c.id === serverChatId)) {
          nextChats = upsertChat(nextChats, {
            id: serverChatId,
            title: deriveChatTitle(cur.prompt),
            modelId: payload.info.modelName,
            taskId: payload.info.taskId,
            systemPrompt: prev.settings.systemInstruction.trim(),
            settings: {
              temperature: payload.info.temperature,
              topK: payload.info.topK,
              topP: payload.info.topP,
              maxTokens: payload.info.maxTokens,
            },
            createdAt: nowMs,
            updatedAt: nowMs,
            pinned: false,
            lastMessagePreview: trimChatPreview(cur.prompt),
            messageCount: oldMsgs.length,
          });
        }

        return {
          ...prev,
          chats: nextChats,
          activeChatId:
            prev.activeChatId === oldKey ||
            (oldKey === DRAFT_KEY && prev.activeChatId === null)
              ? serverChatId
              : prev.activeChatId,
          draftMessages: oldKey === DRAFT_KEY ? [] : prev.draftMessages,
          messagesByChatId: nextMessagesByChat,
          restoredChatModelId:
            prev.activeChatId === oldKey || prev.activeChatId === serverChatId
              ? payload.info.modelName
              : prev.restoredChatModelId,
          restoredChatTaskId:
            prev.activeChatId === oldKey || prev.activeChatId === serverChatId
              ? payload.info.taskId
              : prev.restoredChatTaskId,
          activeStream: {
            ...cur,
            chatKey: serverChatId,
            chatId: serverChatId,
          },
        };
      });
      return { kind: "start" };
    }

    if (payload.kind === "token") {
      this.setState((prev) => {
        const cur = prev.activeStream;
        if (!cur || cur.streamId !== payload.streamId) return prev;
        const nextText = cur.textBuffer + payload.token;
        const nextThinking = payload.thinking
          ? cur.thinkingBuffer + payload.thinking
          : cur.thinkingBuffer;
        const nextStream: ActiveStreamState = {
          ...cur,
          textBuffer: nextText,
          thinkingBuffer: nextThinking,
          hasFirstChunk: true,
        };

        if (cur.hasFirstChunk) {
          return { ...prev, activeStream: nextStream };
        }

        const key = cur.chatId ?? cur.chatKey;
        const msgs = key === DRAFT_KEY ? prev.draftMessages : prev.messagesByChatId[key] ?? [];
        const updatedMsgs = msgs.map((m) =>
          m.id === cur.assistantMsgId ? { ...m, streamStage: "thinking" as const } : m,
        );
        return {
          ...prev,
          activeStream: nextStream,
          draftMessages: key === DRAFT_KEY ? updatedMsgs : prev.draftMessages,
          messagesByChatId:
            key === DRAFT_KEY
              ? prev.messagesByChatId
              : { ...prev.messagesByChatId, [key]: updatedMsgs },
        };
      });
      return { kind: "token" };
    }

    if (payload.kind === "done") {
      const info = payload.info;
      let resolvedId: string | undefined;
      this.setState((prev) => {
        const cur = prev.activeStream;
        if (!cur || cur.streamId !== payload.streamId) return prev;
        const targetId = info.chatId || cur.chatId || cur.chatKey;
        resolvedId = targetId !== DRAFT_KEY ? targetId : undefined;
        const rawFinal = info.finalResponse || cur.textBuffer;
        const cleaned = extractThinkingAndCleanText(
          rawFinal,
          info.thinking ?? (cur.thinkingBuffer || null),
        );

        const prevMsgs =
          targetId === DRAFT_KEY ? prev.draftMessages : prev.messagesByChatId[targetId] ?? [];
        const nextMsgs = prevMsgs.map((m) =>
          m.id === cur.assistantMsgId
            ? {
                ...m,
                text: cleaned.text,
                thinking: cleaned.thinking,
                streaming: false,
                streamStage: undefined,
                revealNew: Boolean(cleaned.text || cleaned.thinking),
                stopped: info.cancelled,
                durationMs: info.durationMs,
                ttftMs: info.ttftMs,
                error: undefined,
              }
            : m,
        );

        const preview = trimChatPreview(cleaned.text || cur.prompt);
        const existingChat = prev.chats.find((c) => c.id === targetId);
        let nextChats = prev.chats;
        if (targetId !== DRAFT_KEY) {
          const updatedSummary: ChatSummaryDto = existingChat
            ? {
                ...existingChat,
                title:
                  existingChat.title === "New chat"
                    ? deriveChatTitle(cur.prompt)
                    : existingChat.title,
                updatedAt: Math.max(nowMs, existingChat.updatedAt),
                lastMessagePreview: preview,
                messageCount: nextMsgs.length,
              }
            : {
                id: targetId,
                title: deriveChatTitle(cur.prompt),
                modelId: prev.restoredChatModelId ?? "",
                taskId: prev.restoredChatTaskId ?? "llm_chat",
                systemPrompt: prev.settings.systemInstruction.trim(),
                settings: {
                  temperature: prev.settings.temperature,
                  topK: prev.settings.topK,
                  topP: prev.settings.topP,
                  maxTokens: prev.settings.maxTokens,
                },
                createdAt: nowMs,
                updatedAt: nowMs,
                pinned: false,
                lastMessagePreview: preview,
                messageCount: nextMsgs.length,
              };
          nextChats = upsertChat(prev.chats, updatedSummary);
        }

        const stillViewingStreamingChat =
          prev.activeChatId === cur.chatId ||
          prev.activeChatId === cur.chatKey ||
          (cur.chatKey === DRAFT_KEY && prev.activeChatId === null);

        return {
          ...prev,
          chats: nextChats,
          activeChatId: stillViewingStreamingChat
            ? resolvedId ?? prev.activeChatId
            : prev.activeChatId,
          draftMessages: targetId === DRAFT_KEY ? nextMsgs : prev.draftMessages,
          messagesByChatId:
            targetId === DRAFT_KEY
              ? prev.messagesByChatId
              : { ...prev.messagesByChatId, [targetId]: nextMsgs },
          activeStream: null,
          isStopping: false,
        };
      });
      return { kind: "done", finishedChatId: resolvedId };
    }

    if (payload.kind === "error") {
      this.setState((prev) => {
        const cur = prev.activeStream;
        if (!cur || cur.streamId !== payload.streamId) return prev;
        const cleaned = extractThinkingAndCleanText(
          cur.textBuffer,
          cur.thinkingBuffer || null,
        );
        const targetId = cur.chatId ?? cur.chatKey;
        const prevMsgs =
          targetId === DRAFT_KEY ? prev.draftMessages : prev.messagesByChatId[targetId] ?? [];
        const nextMsgs = prevMsgs.map((m) =>
          m.id === cur.assistantMsgId
            ? {
                ...m,
                text: cleaned.text,
                thinking: cleaned.thinking,
                streaming: false,
                streamStage: undefined,
                revealNew: Boolean(cleaned.text),
                error: classifyChatError(payload.message, cur.prompt),
              }
            : m,
        );
        return {
          ...prev,
          draftMessages: targetId === DRAFT_KEY ? nextMsgs : prev.draftMessages,
          messagesByChatId:
            targetId === DRAFT_KEY
              ? prev.messagesByChatId
              : { ...prev.messagesByChatId, [targetId]: nextMsgs },
          activeStream: null,
          isStopping: false,
        };
      });
      return { kind: "error" };
    }

    return null;
  }

  openChatDetail(detail: ChatDetailResponse): void {
    this.lastLoadedMaxTokens = detail.chat.settings.maxTokens;
    const mapped: ChatMessageItem[] = detail.messages.map((m) => {
      if (m.role === "user") {
        return { id: m.id, side: "user", text: m.content };
      }
      const cleaned = extractThinkingAndCleanText(m.content, m.thinking ?? null);
      return {
        id: m.id,
        side: "agent",
        text: cleaned.text,
        thinking: cleaned.thinking,
        stopped: m.stopped,
        revealNew: false,
      };
    });

    this.setState((prev) => {
      const prevMsgs = prev.messagesByChatId[detail.chat.id] ?? [];
      // Preserve in-memory messages if this chat is actively streaming or hasn't persisted all local turns yet
      const isStreamingThisChat = prev.activeStream?.chatId === detail.chat.id;
      const finalMsgs =
        isStreamingThisChat || (mapped.length === 0 && prevMsgs.length > 0)
          ? prevMsgs
          : mapped;

      return {
        ...prev,
        activeChatId: detail.chat.id,
        restoredChatModelId: detail.chat.modelId || null,
        restoredChatTaskId: detail.chat.taskId || null,
        messagesByChatId: {
          ...prev.messagesByChatId,
          [detail.chat.id]: finalMsgs,
        },
        settings: {
          ...prev.settings,
          systemInstruction: detail.chat.systemPrompt || "",
          temperature: detail.chat.settings.temperature,
          topK: detail.chat.settings.topK,
          topP: detail.chat.settings.topP,
          maxTokens: detail.chat.settings.maxTokens,
        },
      };
    });
  }

  focusChat(chatId: string): void {
    this.setState((prev) => {
      const summary = prev.chats.find((c) => c.id === chatId);
      return {
        ...prev,
        activeChatId: chatId,
        restoredChatModelId: summary?.modelId || prev.restoredChatModelId,
        restoredChatTaskId: summary?.taskId || prev.restoredChatTaskId,
        chatError: null,
        chatNotice: null,
      };
    });
  }

  clearActiveConversation(): void {
    this.setState((prev) => ({
      ...prev,
      activeChatId: null,
      draftMessages: [],
      restoredChatModelId: null,
      restoredChatTaskId: null,
      chatError: null,
      chatNotice: null,
    }));
  }

  patchChatRecord(record: ChatRecordDto): void {
    this.pendingLocalIds.add(record.id);
    this.setState((prev) => ({
      ...prev,
      chats: prev.chats
        .map((c) => (c.id === record.id ? { ...c, ...record } : c))
        .sort((a, b) => {
          if (b.updatedAt !== a.updatedAt) return b.updatedAt - a.updatedAt;
          return b.createdAt - a.createdAt;
        }),
    }));
  }

  removeChatLocally(chatId: string): void {
    this.pendingLocalIds.delete(chatId);
    this.setState((prev) => {
      const nextById = { ...prev.messagesByChatId };
      delete nextById[chatId];
      const nextDrafts = { ...prev.draftsByChatKey };
      delete nextDrafts[chatId];
      const deletingActive = prev.activeChatId === chatId;
      return {
        ...prev,
        chats: prev.chats.filter((c) => c.id !== chatId),
        activeChatId: deletingActive ? null : prev.activeChatId,
        draftMessages: deletingActive ? [] : prev.draftMessages,
        restoredChatModelId: deletingActive ? null : prev.restoredChatModelId,
        restoredChatTaskId: deletingActive ? null : prev.restoredChatTaskId,
        messagesByChatId: nextById,
        draftsByChatKey: nextDrafts,
      };
    });
  }
}

export const chatStore = new ChatStore();

export function useChatStore(): ChatStoreState {
  return useSyncExternalStore(
    chatStore.subscribe,
    chatStore.getSnapshot,
    chatStore.getSnapshot,
  );
}
