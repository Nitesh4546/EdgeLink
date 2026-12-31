import { Profiler } from "react";
import { act, cleanup, fireEvent, render, screen } from "@testing-library/react";
import { invoke } from "@tauri-apps/api/core";
import { afterEach, expect, it, vi } from "vitest";
import App from "../App";
import { ChatScreen } from "../screens/ChatScreen";
import { chatStore } from "../store/chatStore";
import type { ConnectionSnapshot } from "../types";

vi.mock("@tauri-apps/api/core", () => ({ invoke: vi.fn() }));
vi.mock("@tauri-apps/api/event", () => ({ listen: vi.fn(async () => () => {}) }));

afterEach(() => {
  cleanup();
  chatStore.resetForTest();
  vi.useRealTimers();
  vi.unstubAllGlobals();
  vi.resetAllMocks();
});

it("leaves scheduled device status requests to the backend health probe", async () => {
  vi.useFakeTimers();
  vi.stubGlobal("__TAURI_INTERNALS__", {});
  const snapshot: ConnectionSnapshot = {
    adb: { installed: true, installHint: "" },
    phase: "connected",
    trustedDevices: [],
    handshakeBindAddr: "127.0.0.1:9000",
  };
  const invokeMock = vi.mocked(invoke);
  invokeMock.mockImplementation(async (command) => {
    switch (command) {
      case "get_connection_state": return snapshot;
      case "fetch_tasks": return { tasks: [] };
      case "fetch_models": return { models: [] };
      case "get_hf_token_status": return { configured: false };
      case "fetch_runtime_state": return { state: "IDLE" };
      default: return [];
    }
  });
  const count = (command: string) => invokeMock.mock.calls.filter(([name]) => name === command).length;

  const { unmount } = render(<App />);
  await act(async () => {});
  const initialRuntimeCalls = count("fetch_runtime_state");
  await act(async () => { await vi.advanceTimersByTimeAsync(15_000); });
  expect({
    cacheReads: count("get_cached_chats"),
    statusPolls: count("fetch_device_status"),
    runtimePolls: count("fetch_runtime_state") - initialRuntimeCalls,
  }).toEqual({ cacheReads: 1, statusPolls: 0, runtimePolls: 3 });

  await act(async () => { fireEvent.click(screen.getByRole("button", { name: "Poll Status" })); });
  expect(count("fetch_device_status")).toBe(1);
  const runtimeCalls = count("fetch_runtime_state");
  unmount();
  await vi.advanceTimersByTimeAsync(10_000);
  expect(count("fetch_runtime_state")).toBe(runtimeCalls);
});

it("renders only the visible stage change across 40 incoming tokens", () => {
  const { streamId } = chatStore.beginNewTurn({
    prompt: "Count these chunks",
    modelId: "model",
    taskId: "llm_chat",
  });
  let commits = 0;
  render(
    <Profiler id="chat" onRender={() => { commits += 1; }}>
      <ChatScreen snapshot={null} />
    </Profiler>,
  );
  const initialCommits = commits;
  for (let index = 0; index < 40; index += 1) {
    act(() => {
      chatStore.handleStreamEvent({ kind: "token", streamId, token: "x", thinking: null });
    });
  }
  expect(commits - initialCommits).toBe(1);
  expect(screen.getByRole("status", { name: "Thinking" })).toBeTruthy();

  act(() => {
    chatStore.handleStreamEvent({
      kind: "error",
      streamId,
      error: "usb_disconnected",
      message: "Phone disconnected",
    });
  });
  expect(screen.getByText("x".repeat(40))).toBeTruthy();
  expect(chatStore.getSnapshot().activeStream).toBeNull();
});

it("opens the lazy chat screen from the existing navigation", async () => {
  render(<App />);
  fireEvent.click(screen.getByRole("button", { name: "Chat" }));
  expect(await screen.findByRole("textbox", { name: "Message on-device model" })).toBeTruthy();
});
