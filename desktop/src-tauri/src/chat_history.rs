use crate::models::{
    ChatDetailResponse, ChatMessageRecord, ChatRecord, ChatSettings, ChatSummary, UpdateChatRequest,
};
use serde::{Deserialize, Serialize};
use std::collections::{HashMap, HashSet};
use std::fs;
use std::path::PathBuf;
use std::sync::Mutex;
use std::time::{SystemTime, UNIX_EPOCH};

const CACHE_FILE_NAME: &str = "chat_history_cache.json";
const MAX_TITLE_CHARS: usize = 40;
const MAX_PREVIEW_CHARS: usize = 120;

#[derive(Debug, Clone, Serialize, Deserialize)]
struct PendingField<T> {
    original: T,
    value: T,
}

impl<T: Clone + PartialEq> PendingField<T> {
    fn queue(field: &mut Option<Self>, original: &T, value: T) -> bool {
        match field {
            Some(edit) if edit.value != value => edit.value = value,
            None if *original != value => {
                *field = Some(Self {
                    original: original.clone(),
                    value,
                });
            }
            _ => return false,
        }
        true
    }

    fn patch_value(&self, current: &T) -> Option<T> {
        (current == &self.original && current != &self.value).then(|| self.value.clone())
    }
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct PendingChatEdit {
    title: Option<PendingField<String>>,
    pinned: Option<PendingField<bool>>,
    updated_at: u64,
}

impl PendingChatEdit {
    fn is_empty(&self) -> bool {
        self.title.is_none() && self.pinned.is_none()
    }

    pub(crate) fn patch_for(&self, phone: &ChatSummary) -> UpdateChatRequest {
        UpdateChatRequest {
            title: self
                .title
                .as_ref()
                .and_then(|edit| edit.patch_value(&phone.title)),
            pinned: self
                .pinned
                .as_ref()
                .and_then(|edit| edit.patch_value(&phone.pinned)),
        }
    }

    fn overlay(&self, chat: &mut ChatRecord) {
        if let Some(edit) = &self.title {
            chat.title.clone_from(&edit.value);
        }
        if let Some(edit) = &self.pinned {
            chat.pinned = edit.value;
        }
        if !self.is_empty() {
            chat.updated_at = chat.updated_at.max(self.updated_at);
        }
    }

    fn confirm(&mut self, cached: &mut ChatRecord, phone: &ChatRecord) {
        if self
            .title
            .as_ref()
            .is_some_and(|edit| edit.value == phone.title)
        {
            self.title = None;
            cached.title.clone_from(&phone.title);
        }
        if self
            .pinned
            .as_ref()
            .is_some_and(|edit| edit.value == phone.pinned)
        {
            self.pinned = None;
            cached.pinned = phone.pinned;
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
struct CachedChatEntry {
    chat: ChatRecord,
    #[serde(default)]
    messages: Vec<ChatMessageRecord>,
    #[serde(default)]
    last_message_preview: String,
    #[serde(default)]
    message_count: usize,
    #[serde(default)]
    synced_from_phone: bool,
    #[serde(default, skip_serializing_if = "PendingChatEdit::is_empty")]
    pending_edit: PendingChatEdit,
}

impl CachedChatEntry {
    fn visible_chat(&self) -> ChatRecord {
        let mut chat = self.chat.clone();
        self.pending_edit.overlay(&mut chat);
        chat
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
struct StoredCacheFile {
    #[serde(default)]
    entries: Vec<CachedChatEntry>,
    #[serde(default)]
    pending_deletions: Vec<String>,
}

pub struct ChatHistoryCache {
    file_path: PathBuf,
    data: Mutex<StoredCacheFile>,
}

impl ChatHistoryCache {
    pub fn load(data_dir: PathBuf) -> Self {
        let file_path = data_dir.join(CACHE_FILE_NAME);
        let data = Self::read_from_disk(&file_path);
        Self {
            file_path,
            data: Mutex::new(data),
        }
    }

    fn read_from_disk(path: &PathBuf) -> StoredCacheFile {
        let Ok(raw) = fs::read_to_string(path) else {
            return StoredCacheFile::default();
        };
        serde_json::from_str::<StoredCacheFile>(&raw).unwrap_or_default()
    }

    fn write_to_disk(&self, cache: &StoredCacheFile) -> Result<(), String> {
        if let Some(parent) = self.file_path.parent() {
            fs::create_dir_all(parent)
                .map_err(|e| format!("Failed to create app data dir: {e}"))?;
        }
        let payload = serde_json::to_string_pretty(cache)
            .map_err(|e| format!("Failed to serialize chat history cache: {e}"))?;
        let tmp_path = self.file_path.with_extension("json.tmp");
        fs::write(&tmp_path, payload)
            .map_err(|e| format!("Failed to write chat history temp file: {e}"))?;
        fs::rename(&tmp_path, &self.file_path)
            .map_err(|e| format!("Failed to save chat history cache: {e}"))?;
        Ok(())
    }

    fn now_ms() -> u64 {
        SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|d| d.as_millis() as u64)
            .unwrap_or(0)
    }

    fn sorted_summaries(entries: &[CachedChatEntry]) -> Vec<ChatSummary> {
        let mut summaries: Vec<ChatSummary> = entries
            .iter()
            .map(|e| {
                let chat = e.visible_chat();
                ChatSummary {
                    id: chat.id,
                    title: chat.title,
                    model_id: chat.model_id,
                    task_id: chat.task_id,
                    system_prompt: chat.system_prompt,
                    settings: chat.settings,
                    created_at: chat.created_at,
                    updated_at: chat.updated_at,
                    pinned: chat.pinned,
                    last_message_preview: e.last_message_preview.clone(),
                    message_count: e.message_count.max(e.messages.len()),
                }
            })
            .collect();
        summaries.sort_by(|a, b| {
            b.updated_at
                .cmp(&a.updated_at)
                .then_with(|| b.created_at.cmp(&a.created_at))
        });
        summaries
    }

    pub fn list_summaries(&self) -> Vec<ChatSummary> {
        let guard = self.data.lock().expect("chat cache mutex poisoned");
        Self::sorted_summaries(&guard.entries)
    }

    pub fn search_local(&self, query: &str) -> Vec<ChatSummary> {
        let guard = self.data.lock().expect("chat cache mutex poisoned");
        let q = query.trim().to_lowercase();
        if q.is_empty() {
            return Self::sorted_summaries(&guard.entries);
        }
        let filtered: Vec<CachedChatEntry> = guard
            .entries
            .iter()
            .filter(|e| {
                e.pending_edit
                    .title
                    .as_ref()
                    .map_or(&e.chat.title, |edit| &edit.value)
                    .to_lowercase()
                    .contains(&q)
                    || e.last_message_preview.to_lowercase().contains(&q)
                    || e.messages.iter().any(|m| m.content.to_lowercase().contains(&q))
            })
            .cloned()
            .collect();
        Self::sorted_summaries(&filtered)
    }

    pub fn merge_phone_search(&self, mut chats: Vec<ChatSummary>, query: &str) -> Vec<ChatSummary> {
        let pending = self.pending_edits();
        if pending.is_empty() {
            return chats;
        }

        for chat in &mut chats {
            if let Some(edit) = pending.get(&chat.id) {
                if let Some(title) = &edit.title {
                    chat.title.clone_from(&title.value);
                }
                if let Some(pinned) = &edit.pinned {
                    chat.pinned = pinned.value;
                }
                chat.updated_at = chat.updated_at.max(edit.updated_at);
            }
        }
        let seen: HashSet<_> = chats.iter().map(|chat| chat.id.clone()).collect();
        chats.extend(self.search_local(query).into_iter().filter(|chat| {
            pending.contains_key(&chat.id) && !seen.contains(&chat.id)
        }));
        chats
    }

    pub fn get_detail(&self, chat_id: &str) -> Option<ChatDetailResponse> {
        let guard = self.data.lock().expect("chat cache mutex poisoned");
        guard
            .entries
            .iter()
            .find(|e| e.chat.id == chat_id)
            .map(|e| ChatDetailResponse {
                chat: e.visible_chat(),
                messages: e.messages.clone(),
            })
    }

    pub fn pending_deletions(&self) -> Vec<String> {
        let guard = self.data.lock().expect("chat cache mutex poisoned");
        guard.pending_deletions.clone()
    }

    pub(crate) fn pending_edits(&self) -> HashMap<String, PendingChatEdit> {
        let guard = self.data.lock().expect("chat cache mutex poisoned");
        guard
            .entries
            .iter()
            .filter(|entry| !entry.pending_edit.is_empty())
            .map(|entry| (entry.chat.id.clone(), entry.pending_edit.clone()))
            .collect()
    }

    pub fn unsynced_details(&self) -> Vec<ChatDetailResponse> {
        let guard = self.data.lock().expect("chat cache mutex poisoned");
        let pending_del: HashSet<&str> = guard.pending_deletions.iter().map(String::as_str).collect();
        guard
            .entries
            .iter()
            .filter(|e| !e.synced_from_phone && !pending_del.contains(e.chat.id.as_str()))
            .map(|e| ChatDetailResponse {
                chat: e.visible_chat(),
                messages: e.messages.clone(),
            })
            .collect()
    }

    /// Reconciles cached chats against a complete phone list and acknowledges synced changes.
    /// - Phone wins on updatedAt / metadata conflicts.
    /// - Any previously phone-synced chat missing from `phone_chats` is removed locally.
    pub fn apply_phone_list(
        &self,
        phone_chats: Vec<ChatSummary>,
        synced_deletions: &HashSet<String>,
        synced_uploads: &HashSet<String>,
    ) -> Result<Vec<ChatSummary>, String> {
        let mut stored = self.data.lock().expect("chat cache mutex poisoned");
        let mut guard = stored.clone();
        guard
            .pending_deletions
            .retain(|id| !synced_deletions.contains(id));
        let pending_set: HashSet<String> = guard.pending_deletions.iter().cloned().collect();
        let phone_by_id: HashMap<String, ChatSummary> = phone_chats
            .into_iter()
            .filter(|c| !pending_set.contains(&c.id))
            .map(|c| (c.id.clone(), c))
            .collect();

        // Remove entries deleted on phone (synced earlier, now absent from phone list)
        guard.entries.retain(|entry| {
            let id = &entry.chat.id;
            phone_by_id.contains_key(id) || (!entry.synced_from_phone && !synced_uploads.contains(id))
        });

        for (id, summary) in phone_by_id {
            let phone_record = ChatRecord {
                id: summary.id.clone(),
                title: summary.title.clone(),
                model_id: summary.model_id.clone(),
                task_id: summary.task_id.clone(),
                system_prompt: summary.system_prompt.clone(),
                settings: summary.settings.clone(),
                created_at: summary.created_at,
                updated_at: summary.updated_at,
                pinned: summary.pinned,
            };
            if let Some(existing) = guard.entries.iter_mut().find(|e| e.chat.id == id) {
                existing
                    .pending_edit
                    .confirm(&mut existing.chat, &phone_record);
                if !existing.synced_from_phone
                    || phone_record.updated_at >= existing.chat.updated_at
                    || summary.message_count >= existing.message_count
                {
                    let keep_local_title = (phone_record.title == "New chat"
                        || phone_record.title.trim().is_empty())
                        && !existing.chat.title.trim().is_empty()
                        && existing.chat.title != "New chat";
                    let title = if keep_local_title {
                        existing.chat.title.clone()
                    } else {
                        phone_record.title
                    };
                    let preview = if summary.last_message_preview.trim().is_empty()
                        && !existing.last_message_preview.trim().is_empty()
                    {
                        existing.last_message_preview.clone()
                    } else {
                        summary.last_message_preview
                    };
                    existing.chat = ChatRecord {
                        title,
                        updated_at: phone_record.updated_at.max(existing.chat.updated_at),
                        ..phone_record
                    };
                    existing.last_message_preview = preview;
                    existing.message_count = summary.message_count.max(existing.message_count);
                }
                existing.synced_from_phone = true;
            } else {
                guard.entries.push(CachedChatEntry {
                    chat: phone_record,
                    messages: Vec::new(),
                    last_message_preview: summary.last_message_preview,
                    message_count: summary.message_count,
                    synced_from_phone: true,
                    pending_edit: PendingChatEdit::default(),
                });
            }
        }

        self.write_to_disk(&guard)?;
        *stored = guard;
        Ok(Self::sorted_summaries(&stored.entries))
    }

    pub fn upsert_detail(&self, detail: ChatDetailResponse, synced_from_phone: bool) -> ChatRecord {
        let mut guard = self.data.lock().expect("chat cache mutex poisoned");
        let preview = detail
            .messages
            .last()
            .map(|m| Self::trim_preview(&m.content))
            .unwrap_or_default();
        let count = detail.messages.len();
        let record = if let Some(existing) = guard
            .entries
            .iter_mut()
            .find(|e| e.chat.id == detail.chat.id)
        {
            let newer_metadata = detail.chat.updated_at >= existing.chat.updated_at;
            if newer_metadata {
                existing.chat = detail.chat;
            }
            if newer_metadata || existing.messages.is_empty() {
                existing.messages = detail.messages;
                existing.last_message_preview = preview;
                existing.message_count = count;
            }
            if synced_from_phone {
                existing.synced_from_phone = true;
            }
            existing.visible_chat()
        } else {
            let record = detail.chat.clone();
            guard.entries.push(CachedChatEntry {
                chat: detail.chat,
                messages: detail.messages,
                last_message_preview: preview,
                message_count: count,
                synced_from_phone,
                pending_edit: PendingChatEdit::default(),
            });
            record
        };
        let _ = self.write_to_disk(&guard);
        record
    }

    pub fn confirm_remote_edit(
        &self,
        record: ChatRecord,
        req: &UpdateChatRequest,
    ) -> Result<ChatRecord, String> {
        let mut guard = self.data.lock().expect("chat cache mutex poisoned");
        let mut committed = guard.clone();
        let visible = if let Some(existing) = committed
            .entries
            .iter_mut()
            .find(|e| e.chat.id == record.id)
        {
            if req
                .title
                .as_ref()
                .is_some_and(|title| !title.trim().is_empty())
            {
                existing.pending_edit.title = None;
            }
            if req.pinned.is_some() {
                existing.pending_edit.pinned = None;
            }
            existing.chat = record;
            existing.synced_from_phone = true;
            existing.visible_chat()
        } else {
            let visible = record.clone();
            committed.entries.push(CachedChatEntry {
                chat: record,
                messages: Vec::new(),
                last_message_preview: String::new(),
                message_count: 0,
                synced_from_phone: true,
                pending_edit: PendingChatEdit::default(),
            });
            visible
        };
        self.write_to_disk(&committed)?;
        *guard = committed;
        Ok(visible)
    }

    pub fn patch_local(
        &self,
        chat_id: &str,
        req: &UpdateChatRequest,
    ) -> Result<Option<ChatRecord>, String> {
        let mut guard = self.data.lock().expect("chat cache mutex poisoned");
        let Some(index) = guard.entries.iter().position(|e| e.chat.id == chat_id) else {
            return Ok(None);
        };
        let existing = &mut guard.entries[index];
        let previous = existing.pending_edit.clone();
        let title = req
            .title
            .as_deref()
            .map(str::trim)
            .filter(|t| !t.is_empty());
        let title_changed = title.is_some_and(|title| {
            // The phone limits titles to 80 UTF-16 code units.
            let mut units = 0;
            let title = title
                .chars()
                .take_while(|ch| {
                    units += ch.len_utf16();
                    units <= 80
                })
                .collect();
            PendingField::queue(
                &mut existing.pending_edit.title,
                &existing.chat.title,
                title,
            )
        });
        let pin_changed = req.pinned.is_some_and(|pinned| {
            PendingField::queue(
                &mut existing.pending_edit.pinned,
                &existing.chat.pinned,
                pinned,
            )
        });
        if !title_changed && !pin_changed {
            return Ok(Some(existing.visible_chat()));
        }
        existing.pending_edit.updated_at =
            Self::now_ms().max(existing.chat.updated_at.saturating_add(1));
        let updated = existing.visible_chat();
        if let Err(error) = self.write_to_disk(&guard) {
            guard.entries[index].pending_edit = previous;
            return Err(error);
        }
        Ok(Some(updated))
    }

    #[allow(clippy::too_many_arguments)]
    pub fn upsert_chat_start(
        &self,
        chat_id: &str,
        model_id: &str,
        task_id: &str,
        system_prompt: &str,
        settings: ChatSettings,
        prompt: &str,
    ) {
        if chat_id.is_empty() {
            return;
        }
        let mut guard = self.data.lock().expect("chat cache mutex poisoned");
        let now = Self::now_ms();
        let preview = Self::trim_preview(prompt);
        if let Some(existing) = guard.entries.iter_mut().find(|e| e.chat.id == chat_id) {
            if existing.chat.title == "New chat" && existing.messages.is_empty() {
                existing.chat.title = Self::derive_title(prompt);
            }
            existing.chat.model_id = model_id.to_string();
            existing.chat.task_id = task_id.to_string();
            existing.chat.system_prompt = system_prompt.to_string();
            existing.chat.settings = settings;
            existing.chat.updated_at = now.max(existing.chat.updated_at);
            if existing.last_message_preview.is_empty() {
                existing.last_message_preview = preview;
            }
        } else {
            guard.entries.push(CachedChatEntry {
                chat: ChatRecord {
                    id: chat_id.to_string(),
                    title: Self::derive_title(prompt),
                    model_id: model_id.to_string(),
                    task_id: task_id.to_string(),
                    system_prompt: system_prompt.to_string(),
                    settings,
                    created_at: now,
                    updated_at: now,
                    pinned: false,
                },
                messages: Vec::new(),
                last_message_preview: preview,
                message_count: 0,
                synced_from_phone: false,
                pending_edit: PendingChatEdit::default(),
            });
        }
        let _ = self.write_to_disk(&guard);
    }

    #[allow(clippy::too_many_arguments)]
    pub fn record_local_turn(
        &self,
        chat_id: &str,
        model_id: &str,
        task_id: &str,
        system_prompt: &str,
        settings: ChatSettings,
        prompt: &str,
        response: &str,
        thinking: Option<String>,
        stopped: bool,
    ) {
        if chat_id.is_empty() {
            return;
        }
        let mut guard = self.data.lock().expect("chat cache mutex poisoned");
        let now = Self::now_ms();
        let user_msg = ChatMessageRecord {
            id: format!("local-u-{now}"),
            chat_id: chat_id.to_string(),
            role: "user".to_string(),
            content: prompt.to_string(),
            thinking: None,
            stopped: false,
            created_at: now,
        };
        let assistant_msg = ChatMessageRecord {
            id: format!("local-a-{}", now + 1),
            chat_id: chat_id.to_string(),
            role: "assistant".to_string(),
            content: response.to_string(),
            thinking: thinking.filter(|s| !s.trim().is_empty()),
            stopped,
            created_at: now + 1,
        };
        let preview = Self::trim_preview(if response.is_empty() { prompt } else { response });

        if let Some(existing) = guard.entries.iter_mut().find(|e| e.chat.id == chat_id) {
            if existing.chat.title == "New chat" && existing.messages.is_empty() {
                existing.chat.title = Self::derive_title(prompt);
            }
            existing.chat.model_id = model_id.to_string();
            existing.chat.task_id = task_id.to_string();
            existing.chat.system_prompt = system_prompt.to_string();
            existing.chat.settings = settings;
            existing.chat.updated_at = now + 1;
            existing.messages.push(user_msg);
            if !response.is_empty() || stopped {
                existing.messages.push(assistant_msg);
            }
            existing.last_message_preview = preview;
            existing.message_count = existing.messages.len();
        } else {
            let mut msgs = vec![user_msg];
            if !response.is_empty() || stopped {
                msgs.push(assistant_msg);
            }
            let count = msgs.len();
            guard.entries.push(CachedChatEntry {
                chat: ChatRecord {
                    id: chat_id.to_string(),
                    title: Self::derive_title(prompt),
                    model_id: model_id.to_string(),
                    task_id: task_id.to_string(),
                    system_prompt: system_prompt.to_string(),
                    settings,
                    created_at: now,
                    updated_at: now + 1,
                    pinned: false,
                },
                messages: msgs,
                last_message_preview: preview,
                message_count: count,
                synced_from_phone: false,
                pending_edit: PendingChatEdit::default(),
            });
        }
        let _ = self.write_to_disk(&guard);
    }

    pub fn remove_chat(&self, chat_id: &str, queue_phone_delete: bool) {
        let mut guard = self.data.lock().expect("chat cache mutex poisoned");
        let was_synced = guard
            .entries
            .iter()
            .any(|e| e.chat.id == chat_id && e.synced_from_phone);
        guard.entries.retain(|e| e.chat.id != chat_id);
        if queue_phone_delete && was_synced && !guard.pending_deletions.contains(&chat_id.to_string()) {
            guard.pending_deletions.push(chat_id.to_string());
        }
        let _ = self.write_to_disk(&guard);
    }

    pub fn clear_all(&self) {
        let mut guard = self.data.lock().expect("chat cache mutex poisoned");
        guard.entries.clear();
        guard.pending_deletions.clear();
        let _ = self.write_to_disk(&guard);
    }

    fn trim_preview(text: &str) -> String {
        let collapsed: String = text.split_whitespace().collect::<Vec<_>>().join(" ");
        if collapsed.chars().count() <= MAX_PREVIEW_CHARS {
            collapsed
        } else {
            let clipped: String = collapsed.chars().take(MAX_PREVIEW_CHARS - 1).collect();
            format!("{}…", clipped.trim_end())
        }
    }

    fn derive_title(prompt: &str) -> String {
        let collapsed: String = prompt.split_whitespace().collect::<Vec<_>>().join(" ");
        if collapsed.is_empty() {
            return "New chat".to_string();
        }
        if collapsed.chars().count() <= MAX_TITLE_CHARS {
            collapsed
        } else {
            let clipped: String = collapsed.chars().take(MAX_TITLE_CHARS - 1).collect();
            format!("{}…", clipped.trim_end())
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn temp_dir(name: &str) -> PathBuf {
        let nanos = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap()
            .as_nanos();
        let dir = std::env::temp_dir().join(format!("edge-gallery-chat-cache-{name}-{nanos}"));
        fs::create_dir_all(&dir).unwrap();
        dir
    }

    #[test]
    fn merges_phone_wins_and_propagates_deletions() {
        let dir = temp_dir("merge");
        let cache = ChatHistoryCache::load(dir.clone());

        cache.upsert_detail(
            ChatDetailResponse {
                chat: ChatRecord {
                    id: "c1".into(),
                    title: "Local Old Title".into(),
                    model_id: "Gemma3-1B-IT".into(),
                    task_id: "llm_chat".into(),
                    system_prompt: String::new(),
                    settings: ChatSettings::default(),
                    created_at: 100,
                    updated_at: 200,
                    pinned: false,
                },
                messages: vec![ChatMessageRecord {
                    id: "m1".into(),
                    chat_id: "c1".into(),
                    role: "user".into(),
                    content: "Hello".into(),
                    thinking: None,
                    stopped: false,
                    created_at: 100,
                }],
            },
            true,
        );
        cache.upsert_detail(
            ChatDetailResponse {
                chat: ChatRecord {
                    id: "c2".into(),
                    title: "Deleted On Phone".into(),
                    model_id: "Gemma3-1B-IT".into(),
                    task_id: "llm_chat".into(),
                    system_prompt: String::new(),
                    settings: ChatSettings::default(),
                    created_at: 150,
                    updated_at: 150,
                    pinned: false,
                },
                messages: vec![],
            },
            true,
        );

        // Phone sync returns c1 with newer updated_at & new title, and omits c2 (deleted on phone)
        let merged = cache
            .apply_phone_list(
                vec![ChatSummary {
                    id: "c1".into(),
                    title: "Phone Authoritative Title".into(),
                    model_id: "Gemma3-1B-IT".into(),
                    task_id: "llm_chat".into(),
                    system_prompt: String::new(),
                    settings: ChatSettings::default(),
                    created_at: 100,
                    updated_at: 500,
                    pinned: true,
                    last_message_preview: "Hi back".into(),
                    message_count: 2,
                }],
                &HashSet::new(),
                &HashSet::new(),
            )
            .unwrap();

        assert_eq!(merged.len(), 1);
        assert_eq!(merged[0].title, "Phone Authoritative Title");
        assert!(merged[0].pinned);
        assert!(cache.get_detail("c2").is_none());

        // Offline search still finds message content stored locally
        let hits = cache.search_local("Hello");
        assert_eq!(hits.len(), 1);

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn preserves_unconfirmed_local_turn_against_phone_sync_race() {
        let dir = std::env::temp_dir().join("edge_gallery_chat_history_race_test");
        let _ = fs::remove_dir_all(&dir);
        let cache = ChatHistoryCache::load(dir.clone());

        cache.upsert_chat_start(
            "local-race-1",
            "Gemma3-1B-IT",
            "llm_chat",
            "",
            ChatSettings::default(),
            "What is Rust ownership?",
        );
        cache.record_local_turn(
            "local-race-1",
            "Gemma3-1B-IT",
            "llm_chat",
            "",
            ChatSettings::default(),
            "What is Rust ownership?",
            "Ownership tracks heap memory safely at compile time.",
            None,
            false,
        );

        // Phone sync returns before phone persisted the new chat -> must NOT drop it
        let merged = cache
            .apply_phone_list(vec![], &HashSet::new(), &HashSet::new())
            .unwrap();
        assert_eq!(merged.len(), 1);
        assert_eq!(merged[0].id, "local-race-1");
        assert_eq!(merged[0].title, "What is Rust ownership?");

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn patch_local_updates_pinned_and_survives_phone_sync() {
        let dir = std::env::temp_dir().join("edge_gallery_chat_history_pin_test");
        let _ = fs::remove_dir_all(&dir);
        let cache = ChatHistoryCache::load(dir.clone());

        cache.upsert_chat_start(
            "pin-local-1",
            "Gemma3-1B-IT",
            "llm_chat",
            "",
            ChatSettings::default(),
            "Pin me locally",
        );

        let updated = cache
            .patch_local(
                "pin-local-1",
                &UpdateChatRequest {
                    title: None,
                    pinned: Some(true),
                },
            )
            .expect("local edit should persist")
            .expect("cached chat should update locally");
        assert!(updated.pinned);

        let summaries = cache
            .apply_phone_list(vec![], &HashSet::new(), &HashSet::new())
            .unwrap();
        assert_eq!(summaries.len(), 1);
        assert!(summaries[0].pinned);

        let _ = fs::remove_dir_all(&dir);
    }
}
