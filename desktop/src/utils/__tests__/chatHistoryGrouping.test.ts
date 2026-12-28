import { describe, expect, it } from "vitest";
import type { ChatSummaryDto } from "../../types";
import { groupChatsByRecency } from "../chatHistoryGrouping";

function makeChat(id: string, title: string, updatedAt: number, pinned = false): ChatSummaryDto {
  return {
    id,
    title,
    modelId: "Gemma3-1B-IT",
    taskId: "llm_chat",
    systemPrompt: "",
    settings: { temperature: 0.8, topK: 40, topP: 0.95, maxTokens: 1024 },
    createdAt: updatedAt,
    updatedAt,
    pinned,
    lastMessagePreview: "",
    messageCount: 2,
  };
}

describe("groupChatsByRecency", () => {
  it("groups chats into Pinned, Today, Yesterday, Previous 7 days, and Older", () => {
    const now = new Date(2026, 11, 3, 18, 0, 0).getTime();
    const dayMs = 24 * 60 * 60 * 1000;
    const chats: ChatSummaryDto[] = [
      makeChat("old", "Old chat", now - 20 * dayMs),
      makeChat("week", "Three days ago", now - 3 * dayMs),
      makeChat("yest", "Yesterday", now - 1 * dayMs),
      makeChat("today", "Today chat", now - 10_000),
      makeChat("pin", "Pinned old chat", now - 30 * dayMs, true),
    ];

    const buckets = groupChatsByRecency(chats, now);
    expect(buckets.map((b) => b.label)).toEqual([
      "Pinned",
      "Today",
      "Yesterday",
      "Previous 7 days",
      "Older",
    ]);
    expect(buckets[0].chats[0].id).toBe("pin");
    expect(buckets[1].chats[0].id).toBe("today");
    expect(buckets[2].chats[0].id).toBe("yest");
    expect(buckets[3].chats[0].id).toBe("week");
    expect(buckets[4].chats[0].id).toBe("old");
  });
});
