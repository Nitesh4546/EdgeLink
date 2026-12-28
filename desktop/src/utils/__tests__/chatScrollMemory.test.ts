import { beforeEach, describe, expect, it } from "vitest";
import {
  clearChatScrollMemory,
  getSavedChatScrollState,
  isNearBottom,
  saveChatScrollState,
} from "../chatScrollMemory";

describe("chatScrollMemory", () => {
  beforeEach(() => {
    clearChatScrollMemory();
  });

  it("detects near-bottom within 80px threshold", () => {
    expect(isNearBottom({ scrollTop: 920, scrollHeight: 1500, clientHeight: 500 })).toBe(true);
    expect(isNearBottom({ scrollTop: 919, scrollHeight: 1500, clientHeight: 500 })).toBe(false);
    expect(isNearBottom({ scrollTop: 1000, scrollHeight: 1500, clientHeight: 500 })).toBe(true);
  });

  it("persists and restores per-chat scroll offsets across route switches", () => {
    saveChatScrollState("chat-42", { scrollTop: 340, wasAtBottom: false });
    saveChatScrollState(null, { scrollTop: 0, wasAtBottom: true });

    expect(getSavedChatScrollState("chat-42")).toEqual({
      scrollTop: 340,
      wasAtBottom: false,
    });
    expect(getSavedChatScrollState(null)).toEqual({
      scrollTop: 0,
      wasAtBottom: true,
    });
  });
});
