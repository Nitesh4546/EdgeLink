import React, { useMemo, useState } from "react";
import { Check, Pencil, Pin, Plus, Search, Trash2, X } from "lucide-react";
import type { ChatSummaryDto } from "../types";
import { groupChatsByRecency } from "../utils/chatHistoryGrouping";

interface ChatHistorySidebarProps {
  chats: ChatSummaryDto[];
  activeChatId: string | null;
  searchQuery: string;
  isPaired: boolean;
  isLoadingChat?: boolean;
  streamingChatId?: string | null;
  onSearchChange: (q: string) => void;
  onNewChat: () => void;
  onSelectChat: (chatId: string) => void;
  onRenameChat: (chatId: string, title: string) => Promise<void>;
  onTogglePin: (chatId: string, nextPinned: boolean) => Promise<void>;
  onDeleteChat: (chatId: string) => Promise<void>;
}

export const ChatHistorySidebar: React.FC<ChatHistorySidebarProps> = ({
  chats,
  activeChatId,
  searchQuery,
  isPaired,
  isLoadingChat = false,
  streamingChatId = null,
  onSearchChange,
  onNewChat,
  onSelectChat,
  onRenameChat,
  onTogglePin,
  onDeleteChat,
}) => {
  const [editingId, setEditingId] = useState<string | null>(null);
  const [editingTitle, setEditingTitle] = useState("");
  const [confirmDeleteId, setConfirmDeleteId] = useState<string | null>(null);

  const buckets = useMemo(() => groupChatsByRecency(chats), [chats]);

  const submitRename = async (chatId: string) => {
    const trimmed = editingTitle.trim();
    setEditingId(null);
    if (!trimmed) return;
    await onRenameChat(chatId, trimmed);
  };

  return (
    <aside className="chat-history-sidebar" aria-label="Recent chats">
      <button
        type="button"
        className="m3-btn tonal chat-new-btn"
        onClick={onNewChat}
        disabled={isLoadingChat}
      >
        <Plus size={16} />
        New chat
      </button>

      <div className="chat-history-search">
        <Search size={14} className="chat-history-search-icon" />
        <input
          type="search"
          value={searchQuery}
          onChange={(e) => onSearchChange(e.target.value)}
          placeholder="Search chats..."
          aria-label="Search chats"
        />
      </div>

      {!isPaired && (
        <div className="chat-offline-tag">Phone not connected — showing cached history</div>
      )}

      <div className="chat-history-scroll">
        <div className="chat-history-heading">Recent</div>

        {buckets.length === 0 ? (
          <p className="muted" style={{ margin: "8px 4px" }}>
            {searchQuery.trim()
              ? `No chats matching "${searchQuery.trim()}".`
              : "No conversations yet. Send a message to start."}
          </p>
        ) : (
          buckets.map((bucket) => (
            <div key={bucket.label} className="chat-history-group">
              <div className="chat-history-group-label">{bucket.label}</div>
              {bucket.chats.map((chat) => {
                const isActive = chat.id === activeChatId;
                const isEditing = editingId === chat.id;
                const isConfirming = confirmDeleteId === chat.id;

                if (isEditing) {
                  return (
                    <form
                      key={chat.id}
                      className="chat-history-edit-row"
                      onSubmit={(e) => {
                        e.preventDefault();
                        void submitRename(chat.id);
                      }}
                    >
                      <input
                        type="text"
                        value={editingTitle}
                        onChange={(e) => setEditingTitle(e.target.value)}
                        onKeyDown={(e) => {
                          if (e.key === "Escape") setEditingId(null);
                        }}
                        autoFocus
                        aria-label="Rename chat"
                      />
                      <button type="submit" className="icon-btn sm" aria-label="Save title">
                        <Check size={14} />
                      </button>
                      <button
                        type="button"
                        className="icon-btn sm"
                        onClick={() => setEditingId(null)}
                        aria-label="Cancel rename"
                      >
                        <X size={14} />
                      </button>
                    </form>
                  );
                }

                if (isConfirming) {
                  return (
                    <div key={chat.id} className="chat-history-confirm-row">
                      <span className="muted" style={{ flex: 1 }}>
                        Delete chat?
                      </span>
                      <button
                        type="button"
                        className="m3-btn danger-tonal sm"
                        style={{ height: 26, padding: "0 10px" }}
                        onClick={() => {
                          setConfirmDeleteId(null);
                          void onDeleteChat(chat.id);
                        }}
                      >
                        Delete
                      </button>
                      <button
                        type="button"
                        className="m3-btn outlined sm"
                        style={{ height: 26, padding: "0 8px" }}
                        onClick={() => setConfirmDeleteId(null)}
                      >
                        Cancel
                      </button>
                    </div>
                  );
                }

                return (
                  <div
                    key={chat.id}
                    className={`chat-history-row ${isActive ? "active" : ""}`}
                  >
                    <button
                      type="button"
                      className="chat-history-select"
                      onClick={() => onSelectChat(chat.id)}
                      disabled={isLoadingChat}
                      title={chat.title}
                    >
                      {streamingChatId === chat.id && (
                        <span
                          className="chat-streaming-dot"
                          aria-label="Generating response"
                          title="Generating response"
                        />
                      )}
                      {chat.pinned && <Pin size={12} className="chat-pin-indicator" />}
                      <span className="chat-history-title">{chat.title}</span>
                    </button>

                    <div className="chat-history-actions">
                      <button
                        type="button"
                        className="icon-btn sm"
                        title="Rename"
                        aria-label={`Rename ${chat.title}`}
                        onClick={(e) => {
                          e.stopPropagation();
                          setConfirmDeleteId(null);
                          setEditingId(chat.id);
                          setEditingTitle(chat.title);
                        }}
                      >
                        <Pencil size={13} />
                      </button>
                      <button
                        type="button"
                        className="icon-btn sm"
                        title={chat.pinned ? "Unpin" : "Pin"}
                        aria-label={chat.pinned ? `Unpin ${chat.title}` : `Pin ${chat.title}`}
                        onClick={(e) => {
                          e.stopPropagation();
                          void onTogglePin(chat.id, !chat.pinned);
                        }}
                      >
                        <Pin size={13} />
                      </button>
                      <button
                        type="button"
                        className="icon-btn sm"
                        title={streamingChatId === chat.id ? "Wait for response to finish" : "Delete"}
                        aria-label={`Delete ${chat.title}`}
                        disabled={streamingChatId === chat.id}
                        onClick={(e) => {
                          e.stopPropagation();
                          setEditingId(null);
                          setConfirmDeleteId(chat.id);
                        }}
                      >
                        <Trash2 size={13} />
                      </button>
                    </div>
                  </div>
                );
              })}
            </div>
          ))
        )}
      </div>
    </aside>
  );
};
