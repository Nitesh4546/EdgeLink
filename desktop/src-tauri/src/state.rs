use crate::adb::ARCH_INSTALL_HINT;
use crate::chat_history::ChatHistoryCache;
use crate::models::{
    AdbStatus, ConnectionPhase, ConnectionRequest, ConnectionSnapshot, DeviceStatusResponse,
    PendingPairingRequest, UsbDeviceInfo,
};
use crate::trust_store::TrustStore;
use rand::rngs::OsRng;
use rand::RngCore;
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::time::{Instant, SystemTime, UNIX_EPOCH};
use tauri::{AppHandle, Emitter};
use tokio::sync::{oneshot, watch, Mutex, Notify};

pub const EVENT_CONNECTION_STATE_CHANGED: &str = "connection-state-changed";
pub const HANDSHAKE_BIND_ADDR: &str = "127.0.0.1:9000";

pub struct PairingDecision {
    pub allow: bool,
    pub always_allow: bool,
    pub result_tx: oneshot::Sender<Result<(), String>>,
}

pub struct PendingPairingSlot {
    pub request_id: String,
    pub socket_gen: u64,
    pub request: ConnectionRequest,
    pub received_at_ms: u64,
    pub responder: Option<oneshot::Sender<PairingDecision>>,
    pub last_socket_closed_at: Option<Instant>,
}

pub struct RuntimeState {
    pub adb: AdbStatus,
    pub usb_device: Option<UsbDeviceInfo>,
    pub phase: ConnectionPhase,
    pub session_token: Option<String>,
    pub connected_device: Option<ConnectionRequest>,
    pub last_status: Option<DeviceStatusResponse>,
    pub last_error: Option<String>,
    pub pending_pairing: Option<PendingPairingSlot>,
    pub next_socket_gen: u64,
}

pub struct SharedState {
    pub trust_store: TrustStore,
    pub chat_history: ChatHistoryCache,
    pub chat_sync_lock: Mutex<()>,
    pub http_client: reqwest::Client,
    pub long_http_client: reqwest::Client,
    pub sse_client: reqwest::Client,
    pub inference_client: reqwest::Client,
    pub inner: Mutex<RuntimeState>,
    shutdown_tx: watch::Sender<bool>,
    session_tx: watch::Sender<Option<String>>,
    handshake_started: AtomicBool,
    adb_watcher_started: AtomicBool,
    sse_started: AtomicBool,
    health_probe_started: AtomicBool,
    health_probe_notify: Arc<Notify>,
    chat_stop_tx: watch::Sender<u64>,
}

impl SharedState {
    pub fn new(config_dir: PathBuf, data_dir: PathBuf) -> Self {
        let http_client = reqwest::Client::builder()
            .timeout(std::time::Duration::from_secs(10))
            .build()
            .expect("failed to build reqwest client");
        let long_http_client = reqwest::Client::builder()
            .connect_timeout(std::time::Duration::from_secs(5))
            .timeout(std::time::Duration::from_secs(125))
            .build()
            .expect("failed to build reqwest long-timeout client");
        let sse_client = reqwest::Client::builder()
            .connect_timeout(std::time::Duration::from_secs(5))
            .read_timeout(std::time::Duration::from_secs(35))
            .build()
            .expect("failed to build reqwest SSE client");
        let inference_client = reqwest::Client::builder()
            .connect_timeout(std::time::Duration::from_secs(5))
            .read_timeout(std::time::Duration::from_secs(120))
            .build()
            .expect("failed to build reqwest inference client");
        let (shutdown_tx, _shutdown_rx) = watch::channel(false);
        let (session_tx, _session_rx) = watch::channel(None);
        let (chat_stop_tx, _chat_stop_rx) = watch::channel(0u64);
        Self {
            trust_store: TrustStore::load(config_dir),
            chat_history: ChatHistoryCache::load(data_dir),
            chat_sync_lock: Mutex::new(()),
            http_client,
            long_http_client,
            sse_client,
            inference_client,
            shutdown_tx,
            session_tx,
            chat_stop_tx,
            handshake_started: AtomicBool::new(false),
            adb_watcher_started: AtomicBool::new(false),
            sse_started: AtomicBool::new(false),
            health_probe_started: AtomicBool::new(false),
            health_probe_notify: Arc::new(Notify::new()),
            inner: Mutex::new(RuntimeState {
                adb: AdbStatus {
                    installed: false,
                    version: None,
                    error: Some("Checking adb...".to_string()),
                    install_hint: ARCH_INSTALL_HINT.to_string(),
                },
                usb_device: None,
                phase: ConnectionPhase::WaitingForDevice,
                session_token: None,
                connected_device: None,
                last_status: None,
                last_error: None,
                pending_pairing: None,
                next_socket_gen: 1,
            }),
        }
    }

    pub fn try_mark_handshake_started(&self) -> bool {
        self.handshake_started
            .compare_exchange(false, true, Ordering::SeqCst, Ordering::SeqCst)
            .is_ok()
    }

    pub fn try_mark_adb_watcher_started(&self) -> bool {
        self.adb_watcher_started
            .compare_exchange(false, true, Ordering::SeqCst, Ordering::SeqCst)
            .is_ok()
    }

    pub fn try_mark_sse_started(&self) -> bool {
        self.sse_started
            .compare_exchange(false, true, Ordering::SeqCst, Ordering::SeqCst)
            .is_ok()
    }

    pub fn try_mark_health_probe_started(&self) -> bool {
        self.health_probe_started
            .compare_exchange(false, true, Ordering::SeqCst, Ordering::SeqCst)
            .is_ok()
    }

    pub fn notify_health_probe(&self) {
        self.health_probe_notify.notify_one();
    }

    pub async fn wait_health_probe_wake(&self) {
        self.health_probe_notify.notified().await;
    }

    pub fn subscribe_session(&self) -> watch::Receiver<Option<String>> {
        self.session_tx.subscribe()
    }

    pub fn notify_session_token(&self, token: Option<String>) {
        let _ = self.session_tx.send_replace(token);
    }

    pub fn subscribe_chat_stop(&self) -> watch::Receiver<u64> {
        self.chat_stop_tx.subscribe()
    }

    pub fn notify_chat_stop(&self) {
        let next = self.chat_stop_tx.borrow().wrapping_add(1);
        let _ = self.chat_stop_tx.send(next);
    }

    pub fn subscribe_shutdown(&self) -> watch::Receiver<bool> {
        self.shutdown_tx.subscribe()
    }

    pub fn request_shutdown(&self) {
        let _ = self.shutdown_tx.send(true);
    }

    pub fn now_ms() -> u64 {
        SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|d| d.as_millis() as u64)
            .unwrap_or(0)
    }

    pub fn generate_random_hex(byte_len: usize) -> String {
        let mut bytes = vec![0u8; byte_len];
        OsRng.fill_bytes(&mut bytes);
        let mut out = String::with_capacity(byte_len * 2);
        for b in bytes {
            use std::fmt::Write;
            let _ = write!(&mut out, "{b:02x}");
        }
        out
    }

    pub async fn snapshot(&self) -> ConnectionSnapshot {
        let guard = self.inner.lock().await;
        self.build_snapshot(&guard)
    }

    pub fn build_snapshot(&self, guard: &RuntimeState) -> ConnectionSnapshot {
        ConnectionSnapshot {
            adb: guard.adb.clone(),
            usb_device: guard.usb_device.clone(),
            phase: guard.phase,
            pending_pairing: guard.pending_pairing.as_ref().map(|p| PendingPairingRequest {
                request_id: p.request_id.clone(),
                request: p.request.clone(),
                received_at_ms: p.received_at_ms,
            }),
            connected_device: guard.connected_device.clone(),
            last_status: guard.last_status.clone(),
            trusted_devices: self.trust_store.list(),
            last_error: guard.last_error.clone(),
            handshake_bind_addr: HANDSHAKE_BIND_ADDR.to_string(),
        }
    }

    pub fn emit_snapshot(&self, app: &AppHandle, snapshot: &ConnectionSnapshot) {
        let _ = app.emit(EVENT_CONNECTION_STATE_CHANGED, snapshot);
    }

    pub async fn set_adb_missing(&self, adb: AdbStatus, app: &AppHandle) {
        let snapshot = {
            let mut guard = self.inner.lock().await;
            guard.adb = adb;
            guard.usb_device = None;
            guard.session_token = None;
            guard.connected_device = None;
            guard.last_status = None;
            guard.pending_pairing = None;
            guard.phase = ConnectionPhase::AdbMissing;
            guard.last_error = guard.adb.error.clone();
            self.notify_session_token(None);
            self.build_snapshot(&guard)
        };
        self.emit_snapshot(app, &snapshot);
    }

    pub async fn set_adb_ready_no_device(
        &self,
        adb: AdbStatus,
        error: Option<String>,
        app: &AppHandle,
    ) {
        let snapshot = {
            let mut guard = self.inner.lock().await;
            guard.adb = adb;
            guard.usb_device = None;
            guard.session_token = None;
            guard.connected_device = None;
            guard.last_status = None;
            guard.pending_pairing = None;
            guard.phase = ConnectionPhase::WaitingForDevice;
            guard.last_error = error;
            self.notify_session_token(None);
            self.build_snapshot(&guard)
        };
        self.emit_snapshot(app, &snapshot);
    }

    pub async fn set_usb_device_not_ready(
        &self,
        adb: AdbStatus,
        info: UsbDeviceInfo,
        error: Option<String>,
        app: &AppHandle,
    ) {
        let snapshot = {
            let mut guard = self.inner.lock().await;
            guard.adb = adb;
            guard.usb_device = Some(info);
            guard.session_token = None;
            guard.connected_device = None;
            guard.last_status = None;
            guard.pending_pairing = None;
            guard.phase = ConnectionPhase::WaitingForDevice;
            guard.last_error = error;
            self.notify_session_token(None);
            self.build_snapshot(&guard)
        };
        self.emit_snapshot(app, &snapshot);
    }

    pub async fn set_usb_device_ready(
        &self,
        adb: AdbStatus,
        info: UsbDeviceInfo,
        tunnel_error: Option<String>,
        app: &AppHandle,
    ) {
        let snapshot = {
            let mut guard = self.inner.lock().await;
            let serial_changed = guard
                .usb_device
                .as_ref()
                .map(|d| d.serial != info.serial || d.state != "device")
                .unwrap_or(true);
            guard.adb = adb;
            guard.usb_device = Some(info);
            if serial_changed {
                guard.session_token = None;
                guard.connected_device = None;
                guard.last_status = None;
                guard.pending_pairing = None;
                guard.phase = ConnectionPhase::WaitingForHandshake;
                self.notify_session_token(None);
            } else if guard.session_token.is_some() {
                guard.phase = ConnectionPhase::Connected;
            } else if guard.pending_pairing.is_some() {
                guard.phase = ConnectionPhase::AwaitingApproval;
            } else if guard.phase != ConnectionPhase::StaleToken {
                guard.phase = ConnectionPhase::WaitingForHandshake;
            }
            guard.last_error = tunnel_error;
            self.build_snapshot(&guard)
        };
        self.emit_snapshot(app, &snapshot);
    }
}
