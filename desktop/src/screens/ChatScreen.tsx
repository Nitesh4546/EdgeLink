import React, { useCallback, useEffect, useLayoutEffect, useRef, useState } from "react";
import { invoke } from "@tauri-apps/api/core";
import "katex/dist/katex.min.css";
import "../styles/markdown.css";
import {
  ArrowDown,
  RotateCcw,
  Send,
  SlidersHorizontal,
  Square,
} from "lucide-react";
import { ChatHistorySidebar } from "../components/ChatHistorySidebar";
import { GeneratingDots } from "../components/GeneratingDots";
import { ModelAvatarMark } from "../components/Icons";
import { MarkdownContent } from "../components/MarkdownContent";
import { AgentMessageActions, UserMessageActions } from "../components/MessageActions";
import { chatStore, useChatStore } from "../store/chatStore";
import {
  getSavedChatScrollState,
  isNearBottom,
  saveChatScrollState,
} from "../utils/chatScrollMemory";
import type {
  ChatDetailResponse,
  ChatRecordDto,
  ChatSummaryDto,
  ConnectionSnapshot,
  ModelRuntimeResponse,
  ResetConversationResponse,
  StartChatStreamAck,
} from "../types";

interface ChatScreenProps {
  snapshot: ConnectionSnapshot | null;
  runtimeState?: ModelRuntimeResponse | null;
  pendingRuntimeOp?: { type: "load" | "unload"; modelName?: string } | null;
  chats?: ChatSummaryDto[];
  onRefreshCachedChats?: () => Promise<void>;
  onSyncChats?: () => Promise<void>;
  onNavigateToModels?: () => void;
  onRefreshRuntime?: () => Promise<void>;
  onLoadChatModel?: (modelName: string, taskId?: string, maxTokens?: number | null) => Promise<boolean>;
  onReloadModelWithMaxTokens?: (maxTokens: number) => Promise<boolean>;
}

const SUGGESTED_PROMPTS = [
  "Summarize Android Jetpack Compose layout rules",
  "Compare TCP vs UDP in a concise table",
  "Write a clean TypeScript binary search",
];

function prefersReducedMotion(): boolean {
  return (
    typeof window !== "undefined" &&
    Boolean(window.matchMedia?.("(prefers-reduced-motion: reduce)").matches)
  );
}

export const ChatScreen: React.FC<ChatScreenProps> = ({
  snapshot,
  runtimeState,
  pendingRuntimeOp,
  chats: chatsProp,
  onRefreshCachedChats,
  onSyncChats,
  onNavigateToModels,
  onLoadChatModel,
  onReloadModelWithMaxTokens,
}) => {
  const store = useChatStore();
  const scrollContainerRef = useRef<HTMLDivElement | null>(null);
  const messagesInnerRef = useRef<HTMLDivElement | null>(null);
  const composerFormRef = useRef<HTMLFormElement | null>(null);
  const textareaRef = useRef<HTMLTextAreaElement | null>(null);
  const followingBottomRef = useRef<boolean>(true);
  const scrollModeRef = useRef<"restore" | "jump-bottom" | "smooth-bottom" | null>("restore");
  const prevIsEmptyRef = useRef<boolean | null>(null);
  const lastComposerRectRef = useRef<DOMRect | null>(null);
  const [showScrollToBottom, setShowScrollToBottom] = useState(false);

  const isTauri = typeof window !== "undefined" && "__TAURI_INTERNALS__" in window;
  const status = snapshot?.lastStatus;
  const isPaired = !isTauri || snapshot?.phase === "connected";
  const isModelLoaded = !isTauri || runtimeState?.state === "LOADED";
  const loadedModelName =
    runtimeState?.state === "LOADED"
      ? runtimeState.modelName
      : status?.loadedModel ?? null;

  const recommendedMaxTokens = snapshot?.lastStatus?.recommendedMaxTokens ?? 1024;
  const maxTokensMin = snapshot?.lastStatus?.maxTokensMin ?? 128;
  const maxTokensCeiling =
    snapshot?.lastStatus?.maxTokensMax ?? Math.max(2048, recommendedMaxTokens);
  const {
    activeChatId,
    restoredChatModelId,
    restoredChatTaskId,
    activeStream,
    isStopping,
    isResetting,
    loadingChatDetail,
    searchQuery,
    searchResults,
    chatError,
    chatNotice,
    settings,
  } = store;
  const {
    temperature,
    topK,
    topP,
    maxTokens,
    systemInstruction,
    enableThinking,
    showSettings,
  } = settings;

  const isStreaming = activeStream !== null;
  const isStreamingInActiveChat =
    isStreaming &&
    (activeChatId !== null
      ? activeStream?.chatId === activeChatId
      : activeStream?.chatKey === "__draft__");
  const isStreamingInOtherChat = isStreaming && !isStreamingInActiveChat;
  const chats = chatsProp ?? store.chats;
  const messages = chatStore.getActiveMessages();
  const draft = chatStore.getActiveDraft();

  const activeTaskId = restoredChatTaskId ?? runtimeState?.taskId ?? "llm_chat";
  const needsRestoredModelLoad =
    isTauri &&
    isPaired &&
    Boolean(restoredChatModelId) &&
    (!isModelLoaded || loadedModelName !== restoredChatModelId);
  const displayedChats = searchQuery.trim() && searchResults !== null ? searchResults : chats;

  const loadedModelLabel =
    runtimeState?.state === "LOADING"
      ? `Loading ${runtimeState.modelName ?? "model"}...`
      : runtimeState?.state === "UNLOADING"
        ? "Unloading..."
        : loadedModelName
          ? `${loadedModelName} (${runtimeState?.backend ?? status?.defaultBackend ?? "CPU"})`
          : "No model loaded";

  const isEmpty = messages.length === 0;

  useEffect(() => {
    chatStore.syncRuntimeMaxTokens(
      runtimeState?.state,
      runtimeState?.maxTokens,
      recommendedMaxTokens,
    );
  }, [runtimeState?.state, runtimeState?.maxTokens, recommendedMaxTokens]);

  const handleReloadModelTokens = async () => {
    if (!onReloadModelWithMaxTokens || !isModelLoaded || isStreaming) return;
    chatStore.setChatError(null);
    chatStore.setChatNotice(null);
    const ok = await onReloadModelWithMaxTokens(maxTokens);
    if (ok) {
      chatStore.clearActiveConversation();
      chatStore.setChatNotice(
        `Reloaded ${loadedModelName ?? "model"} with maxTokens = ${maxTokens}.`,
      );
    } else {
      chatStore.setChatError(
        `Failed to reload with ${maxTokens} tokens. Check Models tab for memory details or Load anyway.`,
      );
    }
  };

  const activeChatIdRef = useRef<string | null>(activeChatId);
  useEffect(() => {
    activeChatIdRef.current = activeChatId;
  }, [activeChatId]);

  const focusComposer = useCallback(() => {
    if (typeof window === "undefined") return;
    window.requestAnimationFrame(() => {
      textareaRef.current?.focus();
    });
  }, []);

  // Auto-focus composer on initial entry into ChatScreen
  useEffect(() => {
    focusComposer();
  }, [focusComposer]);

  // Save current scroll offset cleanly on unmount (e.g. switching to Models or Connection)
  useEffect(() => {
    return () => {
      const el = scrollContainerRef.current;
      if (el) {
        saveChatScrollState(activeChatIdRef.current, {
          scrollTop: el.scrollTop,
          wasAtBottom: isNearBottom(el, 80),
        });
      }
    };
  }, []);

  // Auto-grow textarea between 1 line and ~6 lines (144px), then scroll inside itself
  useLayoutEffect(() => {
    const el = textareaRef.current;
    if (!el) return;
    el.style.height = "auto";
    el.style.height = `${Math.min(el.scrollHeight, 144)}px`;
  }, [draft, isEmpty]);

  // Smooth FLIP transition for composer moving between center empty state and bottom dock
  useEffect(() => {
    if (composerFormRef.current) {
      lastComposerRectRef.current = composerFormRef.current.getBoundingClientRect();
    }
  }, [isEmpty, draft, messages.length]);

  useLayoutEffect(() => {
    const wasEmpty = prevIsEmptyRef.current;
    prevIsEmptyRef.current = isEmpty;
    if (wasEmpty === null || wasEmpty === isEmpty) return;
    const prevRect = lastComposerRectRef.current;
    const nextEl = composerFormRef.current;
    if (prefersReducedMotion() || !prevRect || !nextEl || typeof nextEl.animate !== "function") {
      return;
    }
    const nextRect = nextEl.getBoundingClientRect();
    const dy = prevRect.top - nextRect.top;
    if (Math.abs(dy) > 4) {
      nextEl.animate(
        [
          { transform: `translate3d(0, ${dy}px, 0)` },
          { transform: "translate3d(0, 0, 0)" },
        ],
        { duration: 300, easing: "cubic-bezier(0.2, 0, 0, 1)" },
      );
    }
  }, [isEmpty]);

  // Restore scroll position when returning from another screen or jump on opening a Recent chat
  useLayoutEffect(() => {
    const el = scrollContainerRef.current;
    if (!el || isEmpty) return;

    const mode = scrollModeRef.current;
    if (mode === "jump-bottom") {
      el.scrollTop = el.scrollHeight;
      followingBottomRef.current = true;
      setShowScrollToBottom(false);
      saveChatScrollState(activeChatId, { scrollTop: el.scrollHeight, wasAtBottom: true });
      scrollModeRef.current = null;
      return;
    }

    if (mode === "restore") {
      const saved = getSavedChatScrollState(activeChatId);
      if (saved && !saved.wasAtBottom) {
        el.scrollTop = Math.min(saved.scrollTop, el.scrollHeight);
        followingBottomRef.current = false;
        setShowScrollToBottom(!isNearBottom(el, 80));
      } else {
        el.scrollTop = el.scrollHeight;
        followingBottomRef.current = true;
        setShowScrollToBottom(false);
      }
      scrollModeRef.current = null;
    }
  }, [activeChatId, isEmpty, messages.length]);

  // Follow bottom only while user is already near bottom (or right after sending)
  useEffect(() => {
    const el = scrollContainerRef.current;
    if (!el || isEmpty) return;
    if (scrollModeRef.current === "smooth-bottom") {
      scrollModeRef.current = null;
      el.scrollTo({ top: el.scrollHeight, behavior: "smooth" });
      followingBottomRef.current = true;
      setShowScrollToBottom(false);
      return;
    }
    if (followingBottomRef.current) {
      el.scrollTop = el.scrollHeight;
    }
  }, [messages, isEmpty]);

  // Track content height changes during markdown reveal & streaming via ResizeObserver
  useEffect(() => {
    const innerEl = messagesInnerRef.current;
    const scrollEl = scrollContainerRef.current;
    if (!innerEl || !scrollEl || isEmpty || typeof ResizeObserver === "undefined") {
      return;
    }
    const observer = new ResizeObserver(() => {
      if (followingBottomRef.current) {
        scrollEl.scrollTop = scrollEl.scrollHeight;
      } else {
        setShowScrollToBottom(!isNearBottom(scrollEl, 80));
      }
    });
    observer.observe(innerEl);
    return () => observer.disconnect();
  }, [isEmpty]);

  const handleMessagesScroll = () => {
    const el = scrollContainerRef.current;
    if (!el) return;
    const near = isNearBottom(el, 80);
    followingBottomRef.current = near;
    setShowScrollToBottom(!near);
    saveChatScrollState(activeChatId, { scrollTop: el.scrollTop, wasAtBottom: near });
  };

  const handleScrollToBottomClick = () => {
    const el = scrollContainerRef.current;
    if (!el) return;
    followingBottomRef.current = true;
    setShowScrollToBottom(false);
    saveChatScrollState(activeChatId, { scrollTop: el.scrollHeight, wasAtBottom: true });
    el.scrollTo({ top: el.scrollHeight, behavior: "smooth" });
  };

  useEffect(() => {
    if (!showSettings) return;
    const handleKeyDown = (event: KeyboardEvent) => {
      if (event.key === "Escape") {
        event.preventDefault();
        chatStore.setShowSettings(false);
      }
    };
    window.addEventListener("keydown", handleKeyDown);
    return () => window.removeEventListener("keydown", handleKeyDown);
  }, [showSettings]);

  useEffect(() => {
    const trimmed = searchQuery.trim();
    if (!trimmed) {
      chatStore.setSearchResults(null);
      return;
    }
    if (!isTauri) {
      const q = trimmed.toLowerCase();
      chatStore.setSearchResults(
        chats.filter(
          (c) =>
            c.title.toLowerCase().includes(q) ||
            c.lastMessagePreview.toLowerCase().includes(q),
        ),
      );
      return;
    }
    const timer = window.setTimeout(() => {
      void invoke<ChatSummaryDto[]>("search_chats", { query: trimmed })
        .then((res) => chatStore.setSearchResults(res))
        .catch(() => {});
    }, 180);
    return () => window.clearTimeout(timer);
  }, [searchQuery, chats, isTauri]);

  const invokeStreamStart = async (
    streamId: string,
    chatIdForRequest: string | null,
    promptText: string,
  ) => {
    if (!isTauri) {
      chatStore.failStreamPreflight(
        streamId,
        "Desktop runtime unavailable in standalone browser preview.",
      );
      return;
    }
    if (!isPaired) {
      chatStore.failStreamPreflight(
        streamId,
        "Not paired with phone. Open Connection to pair over USB.",
      );
      return;
    }
    if (!isModelLoaded) {
      chatStore.failStreamPreflight(
        streamId,
        "No model is loaded on the phone. Load a model in Models first.",
      );
      return;
    }

    try {
      await invoke<StartChatStreamAck>("start_chat_stream", {
        streamId,
        request: {
          prompt: promptText,
          chatId: chatIdForRequest,
          taskId: activeTaskId,
          systemInstruction: systemInstruction.trim() || null,
          temperature,
          topK,
          topP,
          maxTokens,
          enableThinking,
          resetConversation: false,
        },
      });
    } catch (err) {
      chatStore.failStreamPreflight(streamId, String(err));
    }
  };

  const sendText = async (text: string) => {
    const trimmed = text.trim();
    if (!trimmed || isStreaming) return;
    chatStore.setChatError(null);
    chatStore.setChatNotice(null);

    if (!isTauri) {
      chatStore.setChatError("Desktop runtime unavailable in standalone browser preview.");
      return;
    }
    if (!isPaired) {
      chatStore.setChatError(
        "Phone is not paired over USB yet. Open Connection to pair first.",
      );
      return;
    }
    if (!isModelLoaded) {
      chatStore.setChatError(
        "No model is loaded on the phone. Load a model in the Models tab first.",
      );
      return;
    }

    followingBottomRef.current = true;
    scrollModeRef.current = "smooth-bottom";
    setShowScrollToBottom(false);

    const { chatId, streamId } = chatStore.beginNewTurn({
      prompt: trimmed,
      modelId: loadedModelName ?? "",
      taskId: activeTaskId,
    });

    focusComposer();
    await invokeStreamStart(streamId, chatId, trimmed);
  };

  const handleRetryMessage = async (assistantMsgId: string, retryPrompt: string) => {
    if (isStreaming) return;
    followingBottomRef.current = true;
    scrollModeRef.current = "smooth-bottom";
    setShowScrollToBottom(false);
    const { chatId, streamId } = chatStore.prepareRetryTurn({
      assistantMsgId,
      prompt: retryPrompt,
    });
    await invokeStreamStart(streamId, chatId, retryPrompt);
  };

  const handleStop = async () => {
    if (!isTauri || !isStreaming || isStopping) return;
    chatStore.setStopping(true);
    try {
      await invoke("stop_chat");
    } catch (err) {
      chatStore.setChatError(String(err));
      chatStore.setStopping(false);
    }
  };

  const handleSelectChat = async (chatId: string) => {
    if (!isTauri || chatId === activeChatId) return;
    if (scrollContainerRef.current) {
      saveChatScrollState(activeChatId, {
        scrollTop: scrollContainerRef.current.scrollTop,
        wasAtBottom: isNearBottom(scrollContainerRef.current, 80),
      });
    }
    chatStore.setChatError(null);
    chatStore.setChatNotice(null);
    if (
      activeStream?.chatId === chatId &&
      (chatStore.getSnapshot().messagesByChatId[chatId]?.length ?? 0) > 0
    ) {
      scrollModeRef.current = "jump-bottom";
      chatStore.focusChat(chatId);
      focusComposer();
      return;
    }
    chatStore.setLoadingChatDetail(true);
    try {
      scrollModeRef.current = "jump-bottom";
      const detail = await invoke<ChatDetailResponse>("get_chat_detail", { chatId });
      chatStore.openChatDetail(detail);
      focusComposer();
    } catch (err) {
      chatStore.setChatError(String(err));
    } finally {
      chatStore.setLoadingChatDetail(false);
    }
  };

  const handleRenameChat = async (chatId: string, title: string) => {
    if (!isTauri) return;
    chatStore.setChatError(null);
    try {
      const updated = await invoke<ChatRecordDto>("update_chat", { chatId, request: { title } });
      chatStore.patchChatRecord(updated);
      if (isPaired) {
        await onSyncChats?.();
      }
    } catch (err) {
      chatStore.setChatError(String(err));
    }
  };

  const handleTogglePinChat = async (chatId: string, pinned: boolean) => {
    if (!isTauri) return;
    chatStore.setChatError(null);
    try {
      const updated = await invoke<ChatRecordDto>("update_chat", { chatId, request: { pinned } });
      chatStore.patchChatRecord(updated);
      if (isPaired) {
        await onSyncChats?.();
      }
    } catch (err) {
      chatStore.setChatError(String(err));
    }
  };

  const handleDeleteChat = async (chatId: string) => {
    if (!isTauri) return;
    try {
      await invoke("delete_chat", { chatId });
      chatStore.removeChatLocally(chatId);
      if (isPaired && onSyncChats) {
        await onSyncChats();
      } else if (onRefreshCachedChats) {
        await onRefreshCachedChats();
      }
    } catch (err) {
      chatStore.setChatError(String(err));
    }
  };

  const handleResetChat = async (clearMessages: boolean) => {
    chatStore.setChatError(null);
    chatStore.setChatNotice(null);
    if (clearMessages) {
      scrollModeRef.current = null;
      followingBottomRef.current = true;
      setShowScrollToBottom(false);
      chatStore.clearActiveConversation();
      focusComposer();
    }
    if (!isTauri || !isPaired || !isModelLoaded || isStreaming) {
      return;
    }
    chatStore.setResetting(true);
    try {
      const res = await invoke<ResetConversationResponse>("reset_chat", {
        request: {
          taskId: activeTaskId,
          systemInstruction: systemInstruction.trim() || null,
          temperature,
          topK,
          topP,
          maxTokens,
        },
      });
      if (!clearMessages) {
        chatStore.setChatNotice(res.message);
      }
    } catch (err) {
      chatStore.setChatError(String(err));
    } finally {
      chatStore.setResetting(false);
    }
  };

  const handleSubmit = (e: React.FormEvent) => {
    e.preventDefault();
    if (isStreaming) {
      void handleStop();
    } else {
      void sendText(draft);
    }
  };

  const canSend =
    Boolean(draft.trim()) &&
    isTauri &&
    isPaired &&
    isModelLoaded &&
    !needsRestoredModelLoad;

  const isServerStopped =
    !isPaired &&
    isTauri &&
    Boolean(snapshot?.lastError?.toLowerCase().includes("server stopped"));

  const composerHint =
    isServerStopped
      ? "Phone server stopped — cached chats are read-only until connected"
      : !isPaired && isTauri
        ? "Phone not connected — open Connection to pair"
        : isStreamingInOtherChat
          ? "Another chat is generating a response — wait for it to finish before sending"
          : needsRestoredModelLoad && restoredChatModelId
            ? `Load ${restoredChatModelId} to continue`
            : !isModelLoaded && isTauri
              ? "Load a model to start"
              : null;

  const handleTextareaKeyDown = (e: React.KeyboardEvent<HTMLTextAreaElement>) => {
    const isImeComposing = e.nativeEvent.isComposing || e.nativeEvent.keyCode === 229;
    if (e.key === "Enter" && !e.shiftKey && !isImeComposing) {
      e.preventDefault();
      if (!isStreaming && canSend) {
        void sendText(draft);
      }
    }
  };

  const composer = (
    <>
      <form ref={composerFormRef} className="chat-composer" onSubmit={handleSubmit}>
        <textarea
          ref={textareaRef}
          rows={1}
          className="chat-composer-textarea"
          value={draft}
          onChange={(e) => chatStore.setDraft(e.target.value)}
          onKeyDown={handleTextareaKeyDown}
          placeholder={
            !isPaired && isTauri
              ? "Phone not connected"
              : isStreamingInOtherChat
                ? "Type a draft while another chat generates..."
                : needsRestoredModelLoad && restoredChatModelId
                  ? `Load ${restoredChatModelId} to continue...`
                  : !isModelLoaded && isTauri
                    ? "Load a model to start"
                    : "Ask on-device model..."
          }
          aria-label="Message on-device model"
          disabled={isStreamingInActiveChat || !isPaired}
        />
        {isStreamingInActiveChat ? (
          <button
            type="button"
            className="m3-btn tonal sm"
            onClick={() => void handleStop()}
            disabled={isStopping}
            aria-label="Stop generation"
          >
            <Square size={13} />
            {isStopping ? "Stopping..." : "Stop"}
          </button>
        ) : (
          <button
            type="submit"
            className="m3-btn filled sm"
            aria-label="Send message"
            disabled={!canSend || isStreaming}
          >
            <Send size={14} />
            Send
          </button>
        )}
      </form>
      {composerHint && <div className="chat-composer-hint">{composerHint}</div>}
    </>
  );

  return (
    <div className={`chat-layout ${showSettings ? "with-sheet" : ""}`}>
      <ChatHistorySidebar
        chats={displayedChats}
        activeChatId={activeChatId}
        searchQuery={searchQuery}
        isPaired={isPaired}
        isLoadingChat={loadingChatDetail}
        streamingChatId={activeStream?.chatId ?? null}
        onSearchChange={(q) => chatStore.setSearchQuery(q)}
        onNewChat={() => void handleResetChat(true)}
        onSelectChat={(id) => void handleSelectChat(id)}
        onRenameChat={handleRenameChat}
        onTogglePin={handleTogglePinChat}
        onDeleteChat={handleDeleteChat}
      />

      <section className="chat-viewport">
        <div className="chat-header-bar">
          <div style={{ display: "flex", alignItems: "center", gap: 8, minWidth: 0 }}>
            <span className="chat-header-model">{loadedModelLabel}</span>
          </div>

          <div style={{ display: "flex", alignItems: "center", gap: 8 }}>
            <button
              type="button"
              className="m3-btn outlined sm"
              onClick={() => chatStore.setShowSettings((v) => !v)}
            >
              <SlidersHorizontal size={14} />
              {showSettings ? "Close" : "Settings"}
            </button>
          </div>
        </div>

        <div className="chat-column-banners">
          {chatError && (
            <div className="error-banner" role="alert">
              {chatError}
            </div>
          )}

          {needsRestoredModelLoad && restoredChatModelId && (
            <div className="tonal-notice">
              <span>
                Load <strong>{restoredChatModelId}</strong> to continue this conversation.
              </span>
              {onLoadChatModel && (
                <button
                  type="button"
                  className="m3-btn tonal sm"
                  disabled={pendingRuntimeOp != null || isStreaming}
                  onClick={() =>
                    void onLoadChatModel(
                      restoredChatModelId,
                      restoredChatTaskId ?? undefined,
                      maxTokens,
                    )
                  }
                >
                  {pendingRuntimeOp?.type === "load" &&
                  pendingRuntimeOp.modelName === restoredChatModelId
                    ? "Loading..."
                    : `Load ${restoredChatModelId}`}
                </button>
              )}
            </div>
          )}

          {isTauri && isPaired && !isModelLoaded && !needsRestoredModelLoad && (
            <div className="tonal-notice">
              <span>
                {runtimeState?.state === "LOADING"
                  ? `Loading ${runtimeState.modelName ?? "model"}...`
                  : "Model not loaded. Choose a model."}
              </span>
              {onNavigateToModels && (
                <button type="button" className="m3-btn tonal sm" onClick={onNavigateToModels}>
                  Choose model
                </button>
              )}
            </div>
          )}

          {isTauri && isPaired && isModelLoaded && runtimeState?.preflight?.warning && (
            <div className="warning-banner" style={{ marginTop: 0 }}>
              {runtimeState.preflight.warning}
            </div>
          )}
        </div>

        {isEmpty ? (
          <div className="chat-empty-stage">
            <div className="chat-empty-inner">
              <h1 className="page-title" style={{ marginBottom: 4 }}>
                {isModelLoaded
                  ? loadedModelName
                    ? `Chat with ${loadedModelName}`
                    : "How can I help?"
                  : "Load a model to start"}
              </h1>
              <div className="chat-composer-wrap">{composer}</div>
              {isPaired && isModelLoaded && (
                <div className="chat-suggestion-chips" aria-label="Suggested prompts">
                  {SUGGESTED_PROMPTS.map((prompt) => (
                    <button
                      key={prompt}
                      type="button"
                      className="chat-suggestion-chip"
                      disabled={isStreaming || !isTauri}
                      onClick={() => void sendText(prompt)}
                    >
                      {prompt}
                    </button>
                  ))}
                </div>
              )}
            </div>
          </div>
        ) : (
          <>
            <div
              ref={scrollContainerRef}
              className="chat-messages-scroll"
              aria-label="Chat conversation"
              onScroll={handleMessagesScroll}
            >
              <div ref={messagesInnerRef} className="chat-messages-inner">
                {messages.map((msg, idx) => {
                  if (msg.side === "user") {
                    return (
                      <div key={msg.id} className="chat-row user">
                        <div className="chat-user-bubble">{msg.text}</div>
                        <UserMessageActions promptText={msg.text} />
                      </div>
                    );
                  }

                  let precedingPrompt: string | null = null;
                  for (let i = idx - 1; i >= 0; i -= 1) {
                    if (messages[i].side === "user") {
                      precedingPrompt = messages[i].text;
                      break;
                    }
                  }
                  const regenerateDisabled =
                    isStreaming ||
                    !isTauri ||
                    !isPaired ||
                    !isModelLoaded ||
                    needsRestoredModelLoad;

                  return (
                    <div key={msg.id} className="chat-row agent">
                      <ModelAvatarMark size={28} />
                      <div className="chat-agent-content">
                        {msg.streaming ? (
                          <GeneratingDots stage={msg.streamStage ?? "waiting"} />
                        ) : (
                          <>
                            {(msg.text || msg.thinking) && (
                              <MarkdownContent
                                text={msg.text}
                                thinking={msg.thinking}
                                animateReveal={msg.revealNew}
                              />
                            )}
                            {msg.stopped && (
                              <div className="chat-stopped-note">Stopped</div>
                            )}
                            {msg.error && (
                              <div className="chat-inline-error" role="alert">
                                <div className="chat-inline-error-body">
                                  <div className="chat-inline-error-title">{msg.error.title}</div>
                                  <div className="chat-inline-error-msg">{msg.error.message}</div>
                                </div>
                                <button
                                  type="button"
                                  className="m3-btn outlined sm"
                                  onClick={() =>
                                    void handleRetryMessage(msg.id, msg.error!.retryPrompt)
                                  }
                                  disabled={isStreaming}
                                >
                                  Retry
                                </button>
                              </div>
                            )}
                            {(msg.text.length > 0 || (precedingPrompt != null && !msg.error)) && (
                              <AgentMessageActions
                                markdownText={msg.text}
                                canRegenerate={precedingPrompt != null && !msg.error}
                                regenerateDisabled={regenerateDisabled}
                                durationMs={msg.durationMs}
                                ttftMs={msg.ttftMs}
                                onRegenerate={
                                  precedingPrompt != null
                                    ? () => void handleRetryMessage(msg.id, precedingPrompt!)
                                    : undefined
                                }
                              />
                            )}
                          </>
                        )}
                      </div>
                    </div>
                  );
                })}
              </div>
            </div>

            <div className="chat-composer-dock">
              {showScrollToBottom && (
                <button
                  type="button"
                  className="scroll-to-bottom-btn"
                  aria-label="Scroll to bottom"
                  title="Scroll to bottom"
                  onClick={handleScrollToBottomClick}
                >
                  <ArrowDown size={18} />
                </button>
              )}
              <div className="chat-composer-wrap">{composer}</div>
            </div>
          </>
        )}
      </section>

      {showSettings && (
        <aside className="m3-card settings-sheet" aria-label="Inference settings">
          <div className="card-header" style={{ marginBottom: 4 }}>
            <h2 className="card-title">Parameters</h2>
          </div>

          <label className="slider-field">
            <span className="slider-header">
              <span>Temperature</span>
              <span>{temperature.toFixed(2)}</span>
            </span>
            <input
              type="range"
              className="m3-slider"
              min={0}
              max={2}
              step={0.05}
              value={temperature}
              onChange={(e) =>
                chatStore.updateSettings({ temperature: parseFloat(e.target.value) })
              }
            />
          </label>

          <label className="slider-field">
            <span className="slider-header">
              <span>Top-K</span>
              <span>{topK}</span>
            </span>
            <input
              type="range"
              className="m3-slider"
              min={1}
              max={128}
              step={1}
              value={topK}
              onChange={(e) =>
                chatStore.updateSettings({ topK: parseInt(e.target.value, 10) })
              }
            />
          </label>

          <label className="slider-field">
            <span className="slider-header">
              <span>Top-P</span>
              <span>{topP.toFixed(2)}</span>
            </span>
            <input
              type="range"
              className="m3-slider"
              min={0.1}
              max={1}
              step={0.05}
              value={topP}
              onChange={(e) =>
                chatStore.updateSettings({ topP: parseFloat(e.target.value) })
              }
            />
          </label>

          <label className="slider-field">
            <span className="slider-header">
              <span>
                Max Tokens ({maxTokensMin}–{maxTokensCeiling}, default {recommendedMaxTokens})
              </span>
              <span>{maxTokens}</span>
            </span>
            <input
              type="range"
              className="m3-slider"
              min={maxTokensMin}
              max={maxTokensCeiling}
              step={128}
              value={Math.min(Math.max(maxTokens, maxTokensMin), maxTokensCeiling)}
              onChange={(e) =>
                chatStore.updateSettings({ maxTokens: parseInt(e.target.value, 10) })
              }
            />
          </label>

          <label className="slider-field">
            <span className="slider-header">
              <span>System Prompt</span>
            </span>
            <textarea
              className="chat-textarea"
              value={systemInstruction}
              onChange={(e) =>
                chatStore.updateSettings({ systemInstruction: e.target.value })
              }
              placeholder="Optional system instruction..."
              disabled={isStreaming}
            />
          </label>

          <label style={{ display: "flex", alignItems: "center", gap: 8, fontSize: 13 }}>
            <input
              type="checkbox"
              checked={enableThinking}
              onChange={(e) =>
                chatStore.updateSettings({ enableThinking: e.target.checked })
              }
              disabled={isStreaming}
            />
            <span>Enable thinking tokens (when supported)</span>
          </label>

          {isTauri && isModelLoaded && onReloadModelWithMaxTokens && (
            <>
              {runtimeState?.maxTokens != null && maxTokens !== runtimeState.maxTokens && (
                <p className="muted" style={{ margin: 0 }}>
                  Loaded with {runtimeState.maxTokens} tokens. Reload model to apply {maxTokens}{" "}
                  tokens.
                </p>
              )}
              <button
                type="button"
                className="m3-btn filled sm"
                onClick={() => void handleReloadModelTokens()}
                disabled={
                  isStreaming ||
                  isResetting ||
                  pendingRuntimeOp != null ||
                  maxTokens === runtimeState?.maxTokens
                }
              >
                <RotateCcw size={13} />
                {pendingRuntimeOp?.type === "load"
                  ? "Reloading Model..."
                  : `Reload Model (${maxTokens} tok)`}
              </button>
            </>
          )}

          {isTauri && isModelLoaded && (
            <button
              type="button"
              className="m3-btn tonal sm"
              onClick={() => void handleResetChat(false)}
              disabled={isStreaming || isResetting || pendingRuntimeOp != null}
            >
              <RotateCcw size={13} />
              {isResetting ? "Applying..." : "Apply & Reset Session"}
            </button>
          )}

          {chatNotice && (
            <p className="muted" style={{ margin: 0, color: "var(--md-primary)" }}>
              {chatNotice}
            </p>
          )}
        </aside>
      )}
    </div>
  );
};
