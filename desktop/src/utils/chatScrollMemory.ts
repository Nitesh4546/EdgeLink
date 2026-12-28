export interface SavedChatScrollState {
  scrollTop: number;
  wasAtBottom: boolean;
}

const DRAFT_SCROLL_KEY = "__draft__";
const scrollMemoryMap = new Map<string, SavedChatScrollState>();

export function scrollMemoryKey(chatId: string | null | undefined): string {
  return chatId || DRAFT_SCROLL_KEY;
}

export function isNearBottom(
  metrics: { scrollTop: number; scrollHeight: number; clientHeight: number },
  thresholdPx: number = 80,
): boolean {
  const distanceFromBottom =
    metrics.scrollHeight - (metrics.scrollTop + metrics.clientHeight);
  return distanceFromBottom <= thresholdPx;
}

export function saveChatScrollState(
  chatId: string | null | undefined,
  state: SavedChatScrollState,
): void {
  scrollMemoryMap.set(scrollMemoryKey(chatId), state);
}

export function getSavedChatScrollState(
  chatId: string | null | undefined,
): SavedChatScrollState | undefined {
  return scrollMemoryMap.get(scrollMemoryKey(chatId));
}

export function clearChatScrollMemory(): void {
  scrollMemoryMap.clear();
}
