use crate::api_client::refresh_status_internal;
use crate::models::{ConnectionPhase, ConnectionRequest, ConnectionResponse, HandshakeBye};
use crate::state::{PairingDecision, PendingPairingSlot, SharedState, HANDSHAKE_BIND_ADDR};
use std::net::SocketAddr;
use std::sync::Arc;
use std::time::{Duration, Instant};
use tauri::AppHandle;
use tokio::io::{AsyncBufReadExt, AsyncReadExt, AsyncWriteExt, BufReader};
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::oneshot;

const REQUEST_READ_TIMEOUT: Duration = Duration::from_secs(5);
const HANDSHAKE_ACK_TIMEOUT: Duration = Duration::from_millis(250);
const APPROVAL_WAIT_TIMEOUT: Duration = Duration::from_secs(43);
const STALE_PENDING_EXPIRY: Duration = Duration::from_secs(15);

pub fn spawn_handshake_listener(state: Arc<SharedState>, app: AppHandle) {
    if !state.try_mark_handshake_started() {
        return;
    }

    let mut shutdown_rx = state.subscribe_shutdown();
    tauri::async_runtime::spawn(async move {
        let addr: SocketAddr = match HANDSHAKE_BIND_ADDR.parse() {
            Ok(a) => a,
            Err(err) => {
                let snapshot = {
                    let mut guard = state.inner.lock().await;
                    guard.last_error = Some(format!(
                        "Invalid handshake bind address {HANDSHAKE_BIND_ADDR}: {err}"
                    ));
                    state.build_snapshot(&guard)
                };
                state.emit_snapshot(&app, &snapshot);
                return;
            }
        };

        let listener = match TcpListener::bind(addr).await {
            Ok(l) => l,
            Err(err) => {
                let snapshot = {
                    let mut guard = state.inner.lock().await;
                    guard.last_error = Some(format!(
                        "Failed to bind pairing listener on {HANDSHAKE_BIND_ADDR}: {err}"
                    ));
                    state.build_snapshot(&guard)
                };
                state.emit_snapshot(&app, &snapshot);
                return;
            }
        };

        loop {
            tokio::select! {
                changed = shutdown_rx.changed() => {
                    if changed.is_err() || *shutdown_rx.borrow() {
                        break;
                    }
                }
                accept_res = listener.accept() => {
                    match accept_res {
                        Ok((stream, _peer)) => {
                            let state_clone = Arc::clone(&state);
                            let app_clone = app.clone();
                            tauri::async_runtime::spawn(async move {
                                handle_handshake_connection(stream, state_clone, app_clone).await;
                            });
                        }
                        Err(err) => {
                            let snapshot = {
                                let mut guard = state.inner.lock().await;
                                guard.last_error = Some(format!("Handshake accept error: {err}"));
                                state.build_snapshot(&guard)
                            };
                            state.emit_snapshot(&app, &snapshot);
                            tokio::time::sleep(Duration::from_millis(500)).await;
                        }
                    }
                }
            }
        }
    });
}

async fn handle_handshake_bye(state: &Arc<SharedState>, app: &AppHandle, bye: &HandshakeBye) {
    let maybe_snapshot = {
        let mut guard = state.inner.lock().await;
        let matches_connected = match (&guard.connected_device, &bye.device_id) {
            (Some(dev), Some(id)) => dev.device_id == *id,
            (Some(_), None) => true,
            _ => false,
        };
        let matches_pending = match (&guard.pending_pairing, &bye.device_id) {
            (Some(p), Some(id)) => p.request.device_id == *id,
            _ => false,
        };
        if !matches_connected && !matches_pending && guard.session_token.is_none() {
            None
        } else {
            guard.session_token = None;
            guard.connected_device = None;
            guard.last_status = None;
            if matches_pending {
                guard.pending_pairing = None;
            }
            guard.phase = if guard
                .usb_device
                .as_ref()
                .map(|d| d.tunnels_active)
                .unwrap_or(false)
            {
                ConnectionPhase::WaitingForHandshake
            } else {
                ConnectionPhase::WaitingForDevice
            };
            guard.last_error = Some(match bye.reason.as_deref() {
                Some(reason) if !reason.trim().is_empty() => {
                    format!("Phone server stopped ({reason}). Waiting for Android ServerService.")
                }
                _ => "Phone server stopped. Waiting for Android ServerService.".to_string(),
            });
            state.notify_session_token(None);
            Some(state.build_snapshot(&guard))
        }
    };
    if let Some(snapshot) = maybe_snapshot {
        state.emit_snapshot(app, &snapshot);
    }
}

async fn wait_for_handshake_socket_close<R: AsyncReadExt + Unpin>(reader: &mut R) {
    // Phone closes the handshake socket immediately after ServerSessionManager.onPairingAllowed
    // stores the bearer token; waiting briefly for EOF prevents an immediate /api/status 401 race.
    let mut buf = [0u8; 16];
    let _ = tokio::time::timeout(HANDSHAKE_ACK_TIMEOUT, reader.read(&mut buf)).await;
}

async fn activate_paired_session(
    state: &Arc<SharedState>,
    app: &AppHandle,
    token: String,
    request: ConnectionRequest,
) {
    {
        let mut guard = state.inner.lock().await;
        guard.session_token = Some(token.clone());
        guard.connected_device = Some(request);
        guard.pending_pairing = None;
        guard.last_status = None;
        guard.last_error = None;
        guard.phase = ConnectionPhase::Connected;
        state.notify_session_token(Some(token));
        let snapshot = state.build_snapshot(&guard);
        state.emit_snapshot(app, &snapshot);
    }
    let _ = refresh_status_internal(state, app).await;
}

async fn send_response_line(
    writer: &mut tokio::net::tcp::OwnedWriteHalf,
    response: &ConnectionResponse,
) -> Result<(), String> {
    let mut payload = serde_json::to_string(response)
        .map_err(|e| format!("Failed to serialize ConnectionResponse: {e}"))?;
    payload.push('\n');
    writer
        .write_all(payload.as_bytes())
        .await
        .map_err(|e| format!("Failed to write response to phone: {e}"))?;
    writer
        .flush()
        .await
        .map_err(|e| format!("Failed to flush response to phone: {e}"))?;
    Ok(())
}

async fn handle_handshake_connection(
    stream: TcpStream,
    state: Arc<SharedState>,
    app: AppHandle,
) {
    let (read_half, mut write_half) = stream.into_split();
    let mut reader = BufReader::new(read_half);
    let mut line = String::new();

    let read_res = tokio::time::timeout(REQUEST_READ_TIMEOUT, reader.read_line(&mut line)).await;
    let Ok(Ok(bytes_read)) = read_res else {
        return;
    };
    if bytes_read == 0 || line.trim().is_empty() {
        return;
    }

    let trimmed = line.trim();
    if let Ok(bye) = serde_json::from_str::<HandshakeBye>(trimmed) {
        if bye.msg_type == "bye" {
            handle_handshake_bye(&state, &app, &bye).await;
            return;
        }
    }

    let Ok(request) = serde_json::from_str::<ConnectionRequest>(trimmed) else {
        let _ = send_response_line(
            &mut write_half,
            &ConnectionResponse {
                allowed: false,
                token: None,
                message: Some("Malformed ConnectionRequest JSON".to_string()),
            },
        )
        .await;
        return;
    };

    // Only auto-approve if the user previously chose "Always allow this device".
    if state.trust_store.is_trusted(&request.device_id) {
        let token = SharedState::generate_random_hex(32);
        let response = ConnectionResponse {
            allowed: true,
            token: Some(token.clone()),
            message: Some("Approved (trusted device)".to_string()),
        };
        if send_response_line(&mut write_half, &response).await.is_ok() {
            wait_for_handshake_socket_close(&mut reader).await;
            activate_paired_session(&state, &app, token, request).await;
        }
        return;
    }

    let (tx, rx) = oneshot::channel::<PairingDecision>();
    let (socket_gen, request_id) = {
        let mut guard = state.inner.lock().await;
        let socket_gen = guard.next_socket_gen;
        guard.next_socket_gen += 1;

        let now_ms = SharedState::now_ms();
        let req_id = match guard.pending_pairing.take() {
            Some(existing) if existing.request.device_id == request.device_id => {
                // Deduplicate phone retries for the same device without spawning a second dialog.
                existing.request_id
            }
            _ => SharedState::generate_random_hex(12),
        };

        guard.pending_pairing = Some(PendingPairingSlot {
            request_id: req_id.clone(),
            socket_gen,
            request: request.clone(),
            received_at_ms: now_ms,
            responder: Some(tx),
            last_socket_closed_at: None,
        });
        guard.phase = ConnectionPhase::AwaitingApproval;
        guard.last_error = None;
        let snapshot = state.build_snapshot(&guard);
        state.emit_snapshot(&app, &snapshot);
        (socket_gen, req_id)
    };

    match tokio::time::timeout(APPROVAL_WAIT_TIMEOUT, rx).await {
        Ok(Ok(decision)) => {
            if decision.allow {
                let token = SharedState::generate_random_hex(32);
                let response = ConnectionResponse {
                    allowed: true,
                    token: Some(token.clone()),
                    message: Some("Approved".to_string()),
                };
                match send_response_line(&mut write_half, &response).await {
                    Ok(()) => {
                        if decision.always_allow {
                            let _ = state.trust_store.trust_device(
                                request.device_id.clone(),
                                request.device_name.clone(),
                                request.model.clone(),
                            );
                        }
                        wait_for_handshake_socket_close(&mut reader).await;
                        let _ = decision.result_tx.send(Ok(()));
                        activate_paired_session(&state, &app, token, request).await;
                    }
                    Err(err) => {
                        let _ = decision.result_tx.send(Err(format!(
                            "Phone closed pairing socket before approval was written ({err}); waiting for retry."
                        )));
                    }
                }
            } else {
                let response = ConnectionResponse {
                    allowed: false,
                    token: None,
                    message: Some("Denied by user".to_string()),
                };
                let write_res = send_response_line(&mut write_half, &response).await;
                {
                    let mut guard = state.inner.lock().await;
                    guard.session_token = None;
                    guard.connected_device = None;
                    guard.last_status = None;
                    state.notify_session_token(None);
                    if guard
                        .pending_pairing
                        .as_ref()
                        .map(|p| p.request_id == request_id)
                        .unwrap_or(false)
                    {
                        guard.pending_pairing = None;
                    }
                    guard.phase = if guard.usb_device.as_ref().map(|d| d.tunnels_active).unwrap_or(false) {
                        ConnectionPhase::WaitingForHandshake
                    } else {
                        ConnectionPhase::WaitingForDevice
                    };
                    guard.last_error = Some("Connection denied by user".to_string());
                    let snapshot = state.build_snapshot(&guard);
                    state.emit_snapshot(&app, &snapshot);
                }
                let _ = decision.result_tx.send(write_res);
            }
        }
        Ok(Err(_)) => {
            // Sender dropped because a newer retry socket replaced it or USB disconnected.
        }
        Err(_) => {
            // Timed out waiting for user click: close socket cleanly so phone retries in ~3s.
            {
                let mut guard = state.inner.lock().await;
                if let Some(pending) = guard.pending_pairing.as_mut() {
                    if pending.socket_gen == socket_gen {
                        pending.responder = None;
                        pending.last_socket_closed_at = Some(Instant::now());
                    }
                }
            }

            let state_expire = Arc::clone(&state);
            let app_expire = app.clone();
            tauri::async_runtime::spawn(async move {
                tokio::time::sleep(STALE_PENDING_EXPIRY).await;
                let mut guard = state_expire.inner.lock().await;
                let should_expire = guard
                    .pending_pairing
                    .as_ref()
                    .map(|p| {
                        p.request_id == request_id
                            && p.responder.is_none()
                            && p.last_socket_closed_at
                                .map(|t| t.elapsed() >= STALE_PENDING_EXPIRY)
                                .unwrap_or(false)
                    })
                    .unwrap_or(false);
                if should_expire {
                    guard.pending_pairing = None;
                    if guard.session_token.is_none() {
                        guard.phase = if guard
                            .usb_device
                            .as_ref()
                            .map(|d| d.tunnels_active)
                            .unwrap_or(false)
                        {
                            ConnectionPhase::WaitingForHandshake
                        } else {
                            ConnectionPhase::WaitingForDevice
                        };
                    }
                    let snapshot = state_expire.build_snapshot(&guard);
                    state_expire.emit_snapshot(&app_expire, &snapshot);
                }
            });
        }
    }
}

pub async fn submit_pairing_decision(
    state: &Arc<SharedState>,
    app: &AppHandle,
    request_id: String,
    allow: bool,
    always_allow: bool,
) -> Result<(), String> {
    let responder = {
        let mut guard = state.inner.lock().await;
        let Some(pending) = guard.pending_pairing.as_mut() else {
            return Err("No active pairing request".to_string());
        };
        if pending.request_id != request_id {
            return Err("Pairing request has already been replaced or expired".to_string());
        }
        pending.responder.take()
    };

    let Some(tx) = responder else {
        let snapshot = {
            let mut guard = state.inner.lock().await;
            guard.last_error = Some(
                "Pairing socket timed out and is awaiting phone retry (every ~3s). Please try again."
                    .to_string(),
            );
            state.build_snapshot(&guard)
        };
        state.emit_snapshot(app, &snapshot);
        return Err("Phone retry pending; please click again in a moment".to_string());
    };

    let (result_tx, result_rx) = oneshot::channel();
    tx.send(PairingDecision {
        allow,
        always_allow,
        result_tx,
    })
    .map_err(|_| "Pairing socket closed before decision could be delivered".to_string())?;

    result_rx
        .await
        .map_err(|_| "Pairing handler cancelled".to_string())?
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn random_token_is_unique_and_non_empty() {
        let t1 = SharedState::generate_random_hex(32);
        let t2 = SharedState::generate_random_hex(32);
        assert_eq!(t1.len(), 64);
        assert_eq!(t2.len(), 64);
        assert_ne!(t1, t2);
    }

    #[test]
    fn parses_handshake_bye_control_line() {
        let raw = r#"{"type":"bye","deviceId":"abc-123","reason":"server_stopped"}"#;
        let bye: HandshakeBye = serde_json::from_str(raw).expect("valid bye");
        assert_eq!(bye.msg_type, "bye");
        assert_eq!(bye.device_id.as_deref(), Some("abc-123"));
        assert_eq!(bye.reason.as_deref(), Some("server_stopped"));
        assert!(serde_json::from_str::<ConnectionRequest>(raw).is_err());
    }
}
