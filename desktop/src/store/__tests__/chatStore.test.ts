import { beforeEach, describe, expect, it } from "vitest";
import { ChatStore, mergeFullList, upsertChat } from "../chatStore";
import type { ChatSummaryDto } from "../../types";

describe("ChatStore", () => {
  let store: ChatStore;

  beforeEach(() => {
    store = new ChatStore();
  });

  it("immediately adds a newly started conversation to Recent chats before stream completion", () => {
    const turn = store.beginNewTurn({
      prompt: "Explain Kotlin coroutines clearly for Android",
      modelId: "Gemma3-1B-IT",
      taskId: "llm_chat",
      nowMs: 1_700_000_000_000,
    });

    const snap = store.getSnapshot();
    expect(snap.activeChatId).toBe(turn.chatId);
    expect(snap.chats).toHaveLength(1);
    expect(snap.chats[0].id).toBe(turn.chatId);
    expect(snap.chats[0].title).toBe("Explain Kotlin coroutines clearly for A…");
    expect(snap.chats[0].lastMessagePreview).toBe(
      "Explain Kotlin coroutines clearly for Android",
    );
    expect(store.getActiveMessages()).toHaveLength(2);
    expect(store.getActiveMessages()[1].streaming).toBe(true);
  });

  it("accumulates tokens and completes reply while ChatScreen would be unmounted (route switch)", () => {
    const turn = store.beginNewTurn({
      prompt: "Write a quicksort in Rust",
      modelId: "Gemma3-1B-IT",
      taskId: "llm_chat",
      nowMs: 1_700_000_100_000,
    });

    // Global App listener still delivers events while user views Models or Connection
    store.handleStreamEvent(
      {
        kind: "start",
        streamId: turn.streamId,
        info: {
          chatId: turn.chatId,
          modelName: "Gemma3-1B-IT",
          taskId: "llm_chat",
          temperature: 0.8,
          topK: 40,
          topP: 0.95,
          maxTokens: 1024,
        },
      },
      1_700_000_100_010,
    );

    store.handleStreamEvent({
      kind: "token",
      streamId: turn.streamId,
      token: "```rust\n",
      thinking: null,
    });
    store.handleStreamEvent({
      kind: "token",
      streamId: turn.streamId,
      token: "fn sort() {}\n```",
      thinking: "Planning divide and conquer",
    });

    const midSnap = store.getSnapshot();
    expect(midSnap.activeStream?.textBuffer).toBe("```rust\nfn sort() {}\n```");
    expect(store.getActiveMessages()[1].streamStage).toBe("thinking");

    const doneRes = store.handleStreamEvent(
      {
        kind: "done",
        streamId: turn.streamId,
        info: {
          chatId: turn.chatId,
          finalResponse: "```rust\nfn sort() {}\n```",
          thinking: "Planning divide and conquer",
          durationMs: 900,
          ttftMs: 180,
          chunkCount: 2,
          cancelled: false,
          thermalStatus: "nominal",
          availMemMb: 2800,
        },
      },
      1_700_000_101_000,
    );

    expect(doneRes?.finishedChatId).toBe(turn.chatId);
    const endSnap = store.getSnapshot();
    expect(endSnap.activeStream).toBeNull();
    expect(store.getActiveMessages()[1]).toMatchObject({
      side: "agent",
      text: "```rust\nfn sort() {}\n```",
      thinking: "Planning divide and conquer",
      streaming: false,
      stopped: false,
    });
    expect(endSnap.chats[0].lastMessagePreview).toBe("```rust fn sort() {} ```");
  });

  it("preserves draft input across chat switches and merges phone sync without duplicates", () => {
    store.setDraft("unsent draft message");
    expect(store.getActiveDraft()).toBe("unsent draft message");

    const turn = store.beginNewTurn({
      prompt: "First turn",
      modelId: "Gemma3-1B-IT",
      taskId: "llm_chat",
      nowMs: 1_700_000_200_000,
    });

    // Phone sync fires before backend has returned this new chat -> preserved without duplicates
    store.applyPhoneSyncedChats([
      {
        id: "older-chat",
        title: "Older conversation",
        modelId: "Gemma3-1B-IT",
        taskId: "llm_chat",
        systemPrompt: "",
        settings: { temperature: 0.8, topK: 40, topP: 0.95, maxTokens: 1024 },
        createdAt: 1_699_999_000_000,
        updatedAt: 1_699_999_500_000,
        pinned: false,
        lastMessagePreview: "Old answer",
        messageCount: 2,
      },
    ]);

    expect(store.getSnapshot().chats.map((c) => c.id)).toEqual([
      turn.chatId,
      "older-chat",
    ]);

    // Later phone sync includes the new chat with clock slightly earlier than local updatedAt
    const merged: ChatSummaryDto[] = mergeFullList(
      store.getSnapshot().chats,
      [
        {
          id: turn.chatId,
          title: "New chat",
          modelId: "Gemma3-1B-IT",
          taskId: "llm_chat",
          systemPrompt: "",
          settings: { temperature: 0.8, topK: 40, topP: 0.95, maxTokens: 1024 },
          createdAt: 1_700_000_199_000,
          updatedAt: 1_700_000_199_500,
          pinned: false,
          lastMessagePreview: "",
          messageCount: 2,
        },
        {
          id: "older-chat",
          title: "Older conversation",
          modelId: "Gemma3-1B-IT",
          taskId: "llm_chat",
          systemPrompt: "",
          settings: { temperature: 0.8, topK: 40, topP: 0.95, maxTokens: 1024 },
          createdAt: 1_699_999_000_000,
          updatedAt: 1_699_999_500_000,
          pinned: false,
          lastMessagePreview: "Old answer",
          messageCount: 2,
        },
      ],
    );

    expect(merged).toHaveLength(2);
    expect(merged[0].id).toBe(turn.chatId);
    expect(merged[0].title).toBe("First turn");
    expect(merged[0].lastMessagePreview).toBe("First turn");
  });

  it("restores chats cleanly on simulated app restart from cached summaries", () => {
    const restartedStore = new ChatStore();
    restartedStore.applyCachedChats([
      {
        id: "persisted-1",
        title: "Saved conversation",
        modelId: "Gemma3-1B-IT",
        taskId: "llm_chat",
        systemPrompt: "",
        settings: { temperature: 0.8, topK: 40, topP: 0.95, maxTokens: 1024 },
        createdAt: 1_700_000_000_000,
        updatedAt: 1_700_000_050_000,
        pinned: true,
        lastMessagePreview: "Persisted reply",
        messageCount: 4,
      },
    ]);

    expect(restartedStore.getSnapshot().chats).toHaveLength(1);
    expect(restartedStore.getSnapshot().chats[0].title).toBe("Saved conversation");
  });

  it("updates pinned state via patchChatRecord and preserves newer local pin across phone sync", () => {
    const turn = store.beginNewTurn({
      prompt: "Pin test chat",
      modelId: "Gemma3-1B-IT",
      taskId: "llm_chat",
      nowMs: 1_700_000_000_000,
    });

    store.patchChatRecord({
      id: turn.chatId,
      title: "Pin test chat",
      modelId: "Gemma3-1B-IT",
      taskId: "llm_chat",
      systemPrompt: "",
      settings: { temperature: 0.8, topK: 40, topP: 0.95, maxTokens: 1024 },
      createdAt: 1_700_000_000_000,
      updatedAt: 1_700_000_010_000,
      pinned: true,
    });

    expect(store.getSnapshot().chats[0].pinned).toBe(true);

    store.applyPhoneSyncedChats([
      {
        id: turn.chatId,
        title: "Pin test chat",
        modelId: "Gemma3-1B-IT",
        taskId: "llm_chat",
        systemPrompt: "",
        settings: { temperature: 0.8, topK: 40, topP: 0.95, maxTokens: 1024 },
        createdAt: 1_700_000_000_000,
        updatedAt: 1_700_000_005_000,
        pinned: false,
        lastMessagePreview: "Pin test chat",
        messageCount: 2,
      },
    ]);

    expect(store.getSnapshot().chats[0].pinned).toBe(true);
  });

  const makeChat = (id: string, title: string, updatedAt: number): ChatSummaryDto => ({
    id,
    title,
    modelId: "Gemma3-1B-IT",
    taskId: "llm_chat",
    systemPrompt: "",
    settings: { temperature: 0.8, topK: 40, topP: 0.95, maxTokens: 1024 },
    createdAt: updatedAt - 1000,
    updatedAt,
    pinned: false,
    lastMessagePreview: title,
    messageCount: 2,
  });

  it("(a) upsertChat keeps all other chats when updating or inserting one chat", () => {
    const existing = [
      makeChat("c1", "First", 1000),
      makeChat("c2", "Second", 2000),
      makeChat("c3", "Third", 3000),
    ];
    const updated = makeChat("c2", "Second updated", 4000);
    const res = upsertChat(existing, updated);
    expect(res.map((c) => c.id)).toEqual(["c2", "c3", "c1"]);
    expect(res[0].title).toBe("Second updated");

    const inserted = upsertChat(res, makeChat("c4", "Fourth", 5000));
    expect(inserted.map((c) => c.id)).toEqual(["c4", "c2", "c3", "c1"]);
  });

  it("(b) mergeFullList removes chats deleted on the phone", () => {
    const existing = [
      makeChat("keep-1", "Keep 1", 1000),
      makeChat("deleted-on-phone", "Deleted", 2000),
      makeChat("keep-2", "Keep 2", 3000),
    ];
    const incoming = [makeChat("keep-1", "Keep 1", 1000), makeChat("keep-2", "Keep 2", 3000)];
    const synced = mergeFullList(existing, incoming);
    expect(synced.map((c) => c.id)).toEqual(["keep-2", "keep-1"]);
  });

  it("(c) mergeFullList keeps pending local and active chats during a full sync", () => {
    const existing = [
      makeChat("remote-1", "Remote", 1000),
      makeChat("pending-1", "Pending", 2000),
      makeChat("active-1", "Active", 3000),
    ];
    const synced = mergeFullList(existing, [makeChat("remote-1", "Remote", 1000)], new Set(["pending-1"]), "active-1");
    expect(synced.map((c) => c.id)).toEqual(["active-1", "pending-1", "remote-1"]);
  });

  it("(d) starting and streaming a new turn with 3+ existing chats keeps all sidebar chats visible", () => {
    store.applyPhoneSyncedChats([
      makeChat("c1", "Compose guide", 3000),
      makeChat("c2", "TCP vs UDP", 2000),
      makeChat("c3", "Binary search", 1000),
    ]);

    const turn = store.beginNewTurn({
      prompt: "New streaming question",
      modelId: "Gemma3-1B-IT",
      taskId: "llm_chat",
      nowMs: 4000,
    });
    expect(store.getSnapshot().chats.map((c) => c.id)).toEqual([turn.chatId, "c1", "c2", "c3"]);

    store.handleStreamEvent(
      {
        kind: "start",
        streamId: turn.streamId,
        info: {
          chatId: turn.chatId,
          modelName: "Gemma3-1B-IT",
          taskId: "llm_chat",
          temperature: 0.8,
          topK: 40,
          topP: 0.95,
          maxTokens: 1024,
        },
      },
      4010,
    );
    expect(store.getSnapshot().chats.map((c) => c.id)).toEqual([turn.chatId, "c1", "c2", "c3"]);

    store.handleStreamEvent({ kind: "token", streamId: turn.streamId, token: "Hello", thinking: null });
    expect(store.getSnapshot().chats.map((c) => c.id)).toEqual([turn.chatId, "c1", "c2", "c3"]);

    store.handleStreamEvent(
      {
        kind: "done",
        streamId: turn.streamId,
        info: {
          chatId: turn.chatId,
          finalResponse: "Hello",
          thinking: null,
          durationMs: 100,
          ttftMs: 50,
          chunkCount: 1,
          cancelled: false,
          thermalStatus: "NONE",
          availMemMb: 2900,
        },
      },
      4100,
    );
    expect(store.getSnapshot().chats.map((c) => c.id)).toEqual([turn.chatId, "c1", "c2", "c3"]);
  });

  it("allows switching to another chat mid-stream without clobbering activeChatId on done", () => {
    store.applyPhoneSyncedChats([
      {
        id: "chat-b",
        title: "Second chat",
        modelId: "Gemma3-1B-IT",
        taskId: "llm_chat",
        systemPrompt: "",
        settings: { temperature: 0.8, topK: 40, topP: 0.95, maxTokens: 1024 },
        createdAt: 1_000,
        updatedAt: 2_000,
        pinned: false,
        lastMessagePreview: "Saved question",
        messageCount: 2,
      },
    ]);

    const turn = store.beginNewTurn({
      prompt: "Background prompt",
      modelId: "Gemma3-1B-IT",
      taskId: "llm_chat",
      nowMs: 3_000,
    });
    expect(store.getSnapshot().activeChatId).toBe(turn.chatId);

    // User switches to chat-b while chat-a is still streaming
    store.focusChat("chat-b");
    expect(store.getSnapshot().activeChatId).toBe("chat-b");

    store.handleStreamEvent(
      {
        kind: "start",
        streamId: turn.streamId,
        info: {
          chatId: turn.chatId,
          modelName: "Gemma3-1B-IT",
          taskId: "llm_chat",
          temperature: 0.8,
          topK: 40,
          topP: 0.95,
          maxTokens: 1024,
        },
      },
      3_010,
    );
    expect(store.getSnapshot().activeChatId).toBe("chat-b");

    store.handleStreamEvent({ kind: "token", streamId: turn.streamId, token: "Ready", thinking: null });
    store.handleStreamEvent(
      {
        kind: "done",
        streamId: turn.streamId,
        info: {
          chatId: turn.chatId,
          finalResponse: "Ready",
          thinking: null,
          durationMs: 250,
          ttftMs: 40,
          chunkCount: 1,
          cancelled: false,
          thermalStatus: "NONE",
          availMemMb: 2900,
        },
      },
      3_200,
    );

    const snap = store.getSnapshot();
    expect(snap.activeChatId).toBe("chat-b");
    expect(snap.activeStream).toBeNull();
    const backgroundMsgs = snap.messagesByChatId[turn.chatId] ?? [];
    expect(backgroundMsgs.map((m) => m.text)).toEqual(["Background prompt", "Ready"]);
  });
});
