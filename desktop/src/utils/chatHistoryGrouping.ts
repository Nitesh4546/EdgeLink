import type { ChatSummaryDto } from "../types";

export interface ChatGroupBucket {
  label: "Pinned" | "Today" | "Yesterday" | "Previous 7 days" | "Older";
  chats: ChatSummaryDto[];
}

export function groupChatsByRecency(
  chats: ChatSummaryDto[],
  nowMs: number = Date.now(),
): ChatGroupBucket[] {
  const pinned: ChatSummaryDto[] = [];
  const today: ChatSummaryDto[] = [];
  const yesterday: ChatSummaryDto[] = [];
  const prevWeek: ChatSummaryDto[] = [];
  const older: ChatSummaryDto[] = [];

  const nowDate = new Date(nowMs);
  const startOfToday = new Date(
    nowDate.getFullYear(),
    nowDate.getMonth(),
    nowDate.getDate(),
  ).getTime();
  const startOfYesterday = startOfToday - 24 * 60 * 60 * 1000;
  const startOfSevenDays = startOfToday - 7 * 24 * 60 * 60 * 1000;

  const sorted = [...chats].sort((a, b) => b.updatedAt - a.updatedAt);

  for (const chat of sorted) {
    if (chat.pinned) {
      pinned.push(chat);
      continue;
    }
    const ts = chat.updatedAt;
    if (ts >= startOfToday) {
      today.push(chat);
    } else if (ts >= startOfYesterday) {
      yesterday.push(chat);
    } else if (ts >= startOfSevenDays) {
      prevWeek.push(chat);
    } else {
      older.push(chat);
    }
  }

  const buckets: ChatGroupBucket[] = [];
  if (pinned.length > 0) buckets.push({ label: "Pinned", chats: pinned });
  if (today.length > 0) buckets.push({ label: "Today", chats: today });
  if (yesterday.length > 0) buckets.push({ label: "Yesterday", chats: yesterday });
  if (prevWeek.length > 0) buckets.push({ label: "Previous 7 days", chats: prevWeek });
  if (older.length > 0) buckets.push({ label: "Older", chats: older });
  return buckets;
}
