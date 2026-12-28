use crate::models::{AdbStatus, UsbDeviceInfo};
use crate::state::SharedState;
use std::process::Stdio;
use std::sync::Arc;
use std::time::Duration;
use tauri::AppHandle;
use tokio::io::AsyncReadExt;
use tokio::process::Command;

pub const ARCH_INSTALL_HINT: &str = "sudo pacman -S android-tools";
pub const ANDROID_APP_ID: &str = "com.edgelink.app";
pub const LEGACY_ANDROID_APP_ID: &str = "com.google.aiedge.gallery";
const POLL_FALLBACK_INTERVAL: Duration = Duration::from_secs(2);

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ParsedDeviceLine {
    pub serial: String,
    pub state: String,
    pub model: Option<String>,
    pub product: Option<String>,
    pub is_usb: bool,
}

pub fn parse_adb_devices_l(output: &str) -> Vec<ParsedDeviceLine> {
    let mut devices = Vec::new();
    for line in output.lines() {
        let trimmed = line.trim();
        if trimmed.is_empty() || trimmed.starts_with("List of devices") || trimmed.starts_with('*')
        {
            continue;
        }
        let mut parts = trimmed.split_whitespace();
        let Some(serial) = parts.next() else {
            continue;
        };
        let Some(state) = parts.next() else {
            continue;
        };

        let mut model = None;
        let mut product = None;
        let mut has_usb_tag = false;
        for token in parts {
            if token.starts_with("usb:") {
                has_usb_tag = true;
            } else if let Some(val) = token.strip_prefix("model:") {
                model = Some(val.replace('_', " "));
            } else if let Some(val) = token.strip_prefix("product:") {
                product = Some(val.to_string());
            }
        }

        // TCP/Wi-Fi devices look like host:port and emulators start with emulator-.
        let looks_like_tcp = serial.contains(':');
        let looks_like_emulator = serial.starts_with("emulator-");
        let is_usb = has_usb_tag || (!looks_like_tcp && !looks_like_emulator);

        devices.push(ParsedDeviceLine {
            serial: serial.to_string(),
            state: state.to_string(),
            model,
            product,
            is_usb,
        });
    }
    devices
}

pub async fn check_adb_status() -> AdbStatus {
    match Command::new("adb").arg("version").output().await {
        Ok(out) if out.status.success() => {
            let stdout = String::from_utf8_lossy(&out.stdout);
            let first_line = stdout.lines().next().map(|s| s.trim().to_string());
            AdbStatus {
                installed: true,
                version: first_line,
                error: None,
                install_hint: ARCH_INSTALL_HINT.to_string(),
            }
        }
        Ok(out) => {
            let stderr = String::from_utf8_lossy(&out.stderr).trim().to_string();
            AdbStatus {
                installed: false,
                version: None,
                error: Some(if stderr.is_empty() {
                    format!("adb exited with status {}", out.status)
                } else {
                    stderr
                }),
                install_hint: ARCH_INSTALL_HINT.to_string(),
            }
        }
        Err(err) => AdbStatus {
            installed: false,
            version: None,
            error: Some(format!("adb not found ({err}). Install with: {ARCH_INSTALL_HINT}")),
            install_hint: ARCH_INSTALL_HINT.to_string(),
        },
    }
}

async fn run_adb_d(args: &[&str]) -> Result<String, String> {
    let mut cmd = Command::new("adb");
    cmd.arg("-d");
    for arg in args {
        cmd.arg(arg);
    }
    let output = cmd
        .output()
        .await
        .map_err(|e| format!("Failed to execute adb -d {}: {e}", args.join(" ")))?;
    if output.status.success() {
        Ok(String::from_utf8_lossy(&output.stdout).trim().to_string())
    } else {
        let stderr = String::from_utf8_lossy(&output.stderr).trim().to_string();
        let stdout = String::from_utf8_lossy(&output.stdout).trim().to_string();
        let msg = if !stderr.is_empty() { stderr } else { stdout };
        Err(if msg.is_empty() {
            format!("adb -d {} failed ({})", args.join(" "), output.status)
        } else {
            msg
        })
    }
}

pub async fn refresh_usb_state(state: &Arc<SharedState>, app: &AppHandle) {
    let adb_status = check_adb_status().await;
    if !adb_status.installed {
        state.set_adb_missing(adb_status, app).await;
        return;
    }

    let devices_output = match Command::new("adb").args(["devices", "-l"]).output().await {
        Ok(out) if out.status.success() => String::from_utf8_lossy(&out.stdout).to_string(),
        Ok(out) => {
            let err = String::from_utf8_lossy(&out.stderr).trim().to_string();
            state
                .set_adb_ready_no_device(adb_status, Some(err), app)
                .await;
            return;
        }
        Err(err) => {
            state
                .set_adb_ready_no_device(adb_status, Some(err.to_string()), app)
                .await;
            return;
        }
    };

    let mut usb_devices: Vec<ParsedDeviceLine> = parse_adb_devices_l(&devices_output)
        .into_iter()
        .filter(|d| d.is_usb)
        .collect();

    if usb_devices.is_empty() {
        let has_active_session = {
            let guard = state.inner.lock().await;
            guard.session_token.is_some()
        };
        if has_active_session {
            // Confirm disconnect once after a brief debounce to ignore transient ADB glitches.
            tokio::time::sleep(Duration::from_millis(300)).await;
            if let Ok(out) = Command::new("adb").args(["devices", "-l"]).output().await {
                if out.status.success() {
                    let retry_output = String::from_utf8_lossy(&out.stdout).to_string();
                    usb_devices = parse_adb_devices_l(&retry_output)
                        .into_iter()
                        .filter(|d| d.is_usb)
                        .collect();
                }
            }
        }
    }

    if usb_devices.is_empty() {
        state.set_adb_ready_no_device(adb_status, None, app).await;
        return;
    }

    if usb_devices.len() > 1 {
        let summary = usb_devices
            .iter()
            .map(|d| format!("{} ({})", d.serial, d.state))
            .collect::<Vec<_>>()
            .join(", ");
        state
            .set_adb_ready_no_device(
                adb_status,
                Some(format!(
                    "Multiple USB devices detected ({summary}). Connect only one USB device for `adb -d`."
                )),
                app,
            )
            .await;
        return;
    }

    let dev = &usb_devices[0];
    if dev.state != "device" {
        let note = match dev.state.as_str() {
            "unauthorized" => {
                "USB device is unauthorized. Accept the USB debugging RSA prompt on the phone (or check ADB keys)."
            }
            "offline" => "USB device is offline. Try replugging the USB cable.",
            _ => "USB device is not ready yet.",
        };
        let info = UsbDeviceInfo {
            serial: dev.serial.clone(),
            state: dev.state.clone(),
            model: dev.model.clone(),
            product: dev.product.clone(),
            tunnels_active: false,
            tunnel_error: Some(note.to_string()),
        };
        state
            .set_usb_device_not_ready(adb_status, info, Some(note.to_string()), app)
            .await;
        return;
    }

    // Confirm `-d` resolves cleanly and establish reverse/forward tunnels.
    let reverse_res = run_adb_d(&["reverse", "tcp:9000", "tcp:9000"]).await;
    let forward_res = run_adb_d(&["forward", "tcp:8080", "tcp:8080"]).await;

    let mut tunnel_error = match (reverse_res, forward_res) {
        (Ok(_), Ok(_)) => None,
        (Err(e1), Ok(_)) => Some(format!("adb -d reverse failed: {e1}")),
        (Ok(_), Err(e2)) => Some(format!("adb -d forward failed: {e2}")),
        (Err(e1), Err(e2)) => Some(format!("adb -d reverse/forward failed: {e1}; {e2}")),
    };

    if tunnel_error.is_none() {
        let is_unpaired = {
            let guard = state.inner.lock().await;
            guard.session_token.is_none()
        };
        if is_unpaired {
            let has_edgelink = run_adb_d(&["shell", "pm", "path", ANDROID_APP_ID])
                .await
                .map(|s| !s.trim().is_empty())
                .unwrap_or(false);
            if !has_edgelink {
                let has_legacy = run_adb_d(&["shell", "pm", "path", LEGACY_ANDROID_APP_ID])
                    .await
                    .map(|s| !s.trim().is_empty())
                    .unwrap_or(false);
                if has_legacy {
                    tunnel_error = Some("Install the new EdgeLink app on the phone".to_string());
                }
            }
        }
    }

    let info = UsbDeviceInfo {
        serial: dev.serial.clone(),
        state: dev.state.clone(),
        model: dev.model.clone(),
        product: dev.product.clone(),
        tunnels_active: tunnel_error.is_none(),
        tunnel_error: tunnel_error.clone(),
    };
    state
        .set_usb_device_ready(adb_status, info, tunnel_error.clone(), app)
        .await;

    if tunnel_error.is_none() {
        let should_poke_reconnect = {
            let guard = state.inner.lock().await;
            guard.session_token.is_none() && guard.pending_pairing.is_none()
        };
        if should_poke_reconnect {
            let http = state.http_client.clone();
            tauri::async_runtime::spawn(async move {
                let _ = http
                    .post("http://127.0.0.1:8080/api/pair/reconnect")
                    .timeout(Duration::from_secs(1))
                    .send()
                    .await;
            });
        }
    }
}

pub fn spawn_adb_watcher(state: Arc<SharedState>, app: AppHandle) {
    if !state.try_mark_adb_watcher_started() {
        return;
    }

    let mut shutdown_rx = state.subscribe_shutdown();
    tauri::async_runtime::spawn(async move {
        refresh_usb_state(&state, &app).await;

        loop {
            if *shutdown_rx.borrow() {
                break;
            }
            let tracked = run_track_devices_session(&state, &app, &mut shutdown_rx).await;
            if *shutdown_rx.borrow() {
                break;
            }
            let sleep_duration = if !tracked {
                POLL_FALLBACK_INTERVAL
            } else {
                Duration::from_millis(500)
            };
            tokio::select! {
                changed = shutdown_rx.changed() => {
                    if changed.is_err() || *shutdown_rx.borrow() {
                        break;
                    }
                }
                _ = tokio::time::sleep(sleep_duration) => {}
            }
            refresh_usb_state(&state, &app).await;
        }
    });
}

async fn run_track_devices_session(
    state: &Arc<SharedState>,
    app: &AppHandle,
    shutdown_rx: &mut tokio::sync::watch::Receiver<bool>,
) -> bool {
    let Ok(mut child) = Command::new("adb")
        .arg("track-devices")
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .spawn()
    else {
        return false;
    };

    let Some(mut stdout) = child.stdout.take() else {
        let _ = child.kill().await;
        return false;
    };

    loop {
        let mut len_buf = [0u8; 4];
        let read_len = tokio::select! {
            changed = shutdown_rx.changed() => {
                if changed.is_err() || *shutdown_rx.borrow() {
                    break;
                }
                continue;
            }
            res = stdout.read_exact(&mut len_buf) => res,
        };
        if read_len.is_err() {
            break;
        }
        let Ok(len_str) = std::str::from_utf8(&len_buf) else {
            break;
        };
        let Ok(payload_len) = usize::from_str_radix(len_str, 16) else {
            break;
        };
        if payload_len > 1_048_576 {
            break;
        }
        let mut payload = vec![0u8; payload_len];
        if payload_len > 0 {
            let read_payload = tokio::select! {
                changed = shutdown_rx.changed() => {
                    if changed.is_err() || *shutdown_rx.borrow() {
                        break;
                    }
                    continue;
                }
                res = stdout.read_exact(&mut payload) => res,
            };
            if read_payload.is_err() {
                break;
            }
        }
        refresh_usb_state(state, app).await;
    }

    let _ = child.kill().await;
    let _ = child.wait().await;
    true
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_usb_and_ignores_tcp_and_emulator() {
        let sample = "\
List of devices attached
R58R812345X            device usb:1-2 product:a22x model:SM_A226B device:a22x transport_id:4
192.168.1.45:5555      device product:foo model:Pixel_7 transport_id:2
emulator-5554          device product:sdk_gphone model:sdk transport_id:1
";
        let parsed = parse_adb_devices_l(sample);
        assert_eq!(parsed.len(), 3);
        assert!(parsed[0].is_usb);
        assert_eq!(parsed[0].serial, "R58R812345X");
        assert_eq!(parsed[0].model.as_deref(), Some("SM A226B"));
        assert!(!parsed[1].is_usb);
        assert!(!parsed[2].is_usb);
    }

    #[test]
    fn parses_unauthorized_usb_device() {
        let sample = "List of devices attached\nABC123\tunauthorized usb:3-1\n";
        let parsed = parse_adb_devices_l(sample);
        assert_eq!(parsed.len(), 1);
        assert!(parsed[0].is_usb);
        assert_eq!(parsed[0].state, "unauthorized");
    }
}
