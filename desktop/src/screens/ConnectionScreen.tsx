import React, { useState } from "react";
import {
  Activity,
  AlertTriangle,
  Check,
  CheckCircle2,
  Copy,
  Cpu,
  RefreshCw,
  ShieldCheck,
  Smartphone,
  Trash2,
  Unplug,
  Usb,
} from "lucide-react";
import type { ConnectionPhase, ConnectionSnapshot } from "../types";

interface ConnectionScreenProps {
  snapshot: ConnectionSnapshot | null;
  busyAction: string | null;
  uiError: string | null;
  alwaysAllowChecked: boolean;
  onAlwaysAllowChange: (checked: boolean) => void;
  onRefreshAdb: () => void;
  onRefreshStatus: () => void;
  onDisconnect: () => void;
  onPairingResponse: (allow: boolean, forceAlwaysAllow?: boolean) => void;
  onForgetDevice: (deviceId: string) => void;
}

export const ConnectionScreen: React.FC<ConnectionScreenProps> = ({
  snapshot,
  busyAction,
  uiError,
  alwaysAllowChecked,
  onAlwaysAllowChange,
  onRefreshAdb,
  onRefreshStatus,
  onDisconnect,
  onPairingResponse,
  onForgetDevice,
}) => {
  const [copiedDozeCmd, setCopiedDozeCmd] = useState(false);
  const currentPhase: ConnectionPhase = snapshot?.phase ?? "waiting_for_device";
  const pending = snapshot?.pendingPairing ?? null;
  const status = snapshot?.lastStatus ?? null;

  const chipVariant =
    currentPhase === "connected"
      ? "ok"
      : currentPhase === "adb_missing" || currentPhase === "stale_token"
        ? "err"
        : "warn";

  const phaseText: Record<ConnectionPhase, string> = {
    adb_missing: "ADB Not Installed",
    waiting_for_device: "Waiting for USB Device",
    waiting_for_handshake: "Waiting for Phone Handshake",
    awaiting_approval: "Pairing Request Pending",
    connected: "Connected & Paired",
    stale_token: "Session Expired (Re-pairing)",
  };

  return (
    <div className="centered-content">
      <div className="card-header" style={{ marginBottom: 0 }}>
        <div>
          <h1 className="page-title">USB Connection</h1>
          <p className="muted" style={{ margin: "4px 0 0" }}>
            Local USB pairing and phone inference status.
          </p>
        </div>

        <div className="btn-row" style={{ marginTop: 0 }}>
          <span className={`status-chip ${chipVariant}`}>
            <span className="status-dot" />
            {phaseText[currentPhase]}
          </span>
          <button
            className="m3-btn outlined sm"
            type="button"
            onClick={onRefreshAdb}
            disabled={busyAction !== null}
          >
            <RefreshCw size={14} />
            Refresh ADB
          </button>
          {currentPhase === "connected" && (
            <>
              <button
                className="m3-btn tonal sm"
                type="button"
                onClick={onRefreshStatus}
                disabled={busyAction !== null}
              >
                <Activity size={14} />
                Poll Status
              </button>
              <button
                className="m3-btn danger-tonal sm"
                type="button"
                onClick={onDisconnect}
                disabled={busyAction !== null}
              >
                <Unplug size={14} />
                Disconnect
              </button>
            </>
          )}
        </div>
      </div>

      {(uiError || snapshot?.lastError) && (
        <div className="error-banner" role="alert">
          {uiError || snapshot?.lastError}
        </div>
      )}

      {snapshot && !snapshot.adb.installed && (
        <section className="m3-card error-surface">
          <div className="card-header">
            <h2 className="card-title" style={{ color: "inherit" }}>
              <AlertTriangle size={18} />
              ADB Is Not Installed
            </h2>
          </div>
          <p style={{ margin: 0, fontSize: 13 }}>
            Android Debug Bridge (adb) is required to communicate with the phone over USB. Install
            it on Arch Linux and click Refresh ADB:
          </p>
          <div className="cmd-block">{snapshot.adb.installHint}</div>
        </section>
      )}

      {pending && (
        <section className="m3-card highlight" aria-live="polite">
          <div className="card-header">
            <h2 className="card-title">
              <ShieldCheck size={18} />
              {pending.request.deviceName || pending.request.model} wants to connect
            </h2>
            <span className="status-chip warn">
              <span className="status-dot" />
              Verify code
            </span>
          </div>

          <div className="pairing-code-box">{pending.request.pairingCode}</div>

          <div className="kv-grid">
            <div className="kv-item">
              <div className="kv-label">Model</div>
              <div className="kv-value">{pending.request.model}</div>
            </div>
            <div className="kv-item">
              <div className="kv-label">Android / App</div>
              <div className="kv-value">
                Android {pending.request.androidVersion} · v{pending.request.appVersion}
              </div>
            </div>
            <div className="kv-item">
              <div className="kv-label">Free / Total RAM</div>
              <div className="kv-value">
                {pending.request.freeRamMb} / {pending.request.totalRamMb} MB
              </div>
            </div>
            <div className="kv-item">
              <div className="kv-label">Battery &amp; Thermal</div>
              <div className="kv-value">
                {pending.request.batteryPercent}% · {pending.request.batteryTempC.toFixed(1)}°C (
                {pending.request.thermalStatus})
              </div>
            </div>
          </div>

          <label className="checkbox-row">
            <input
              type="checkbox"
              checked={alwaysAllowChecked}
              onChange={(e) => onAlwaysAllowChange(e.target.checked)}
            />
            Always allow this device ({pending.request.deviceId})
          </label>

          <div className="btn-row">
            <button
              className="m3-btn filled"
              type="button"
              onClick={() => onPairingResponse(true)}
              disabled={busyAction !== null}
            >
              <CheckCircle2 size={16} />
              Allow
            </button>
            <button
              className="m3-btn tonal"
              type="button"
              onClick={() => onPairingResponse(true, true)}
              disabled={busyAction !== null}
            >
              Always allow this device
            </button>
            <button
              className="m3-btn outlined"
              type="button"
              onClick={() => onPairingResponse(false)}
              disabled={busyAction !== null}
            >
              Deny
            </button>
          </div>
        </section>
      )}

      <div className="grid-2">
        <section className="m3-card">
          <div className="card-header">
            <h2 className="card-title">
              <Usb size={18} />
              ADB &amp; USB Tunnel Status
            </h2>
            <span
              className={`status-chip ${snapshot?.usbDevice?.tunnelsActive ? "ok" : "neutral"}`}
            >
              <span className="status-dot" />
              {snapshot?.usbDevice?.tunnelsActive ? "Tunnels active" : "Standby"}
            </span>
          </div>
          <div className="kv-grid">
            <div className="kv-item">
              <div className="kv-label">ADB</div>
              <div className="kv-value">
                {snapshot?.adb.installed ? snapshot.adb.version || "Installed" : "Missing"}
              </div>
            </div>
            <div className="kv-item">
              <div className="kv-label">Handshake Listener</div>
              <div className="kv-value">{snapshot?.handshakeBindAddr ?? "127.0.0.1:9000"}</div>
            </div>
            <div className="kv-item">
              <div className="kv-label">USB Device (-d)</div>
              <div className="kv-value">
                {snapshot?.usbDevice
                  ? `${snapshot.usbDevice.serial} (${snapshot.usbDevice.state})`
                  : "No USB device"}
              </div>
            </div>
            <div className="kv-item">
              <div className="kv-label">Port Forwards</div>
              <div className="kv-value">
                {snapshot?.usbDevice?.tunnelsActive ? "9000 rev / 8080 fwd" : "Inactive"}
              </div>
            </div>
          </div>
        </section>

        <section className="m3-card">
          <div className="card-header">
            <h2 className="card-title">
              <Smartphone size={18} />
              Phone Server Status
            </h2>
            <span className={`status-chip ${status ? "ok" : "neutral"}`}>
              <span className="status-dot" />
              {status ? "Online" : "Unpaired"}
            </span>
          </div>
          {status ? (
            <div className="kv-grid">
              <div className="kv-item">
                <div className="kv-label">Device</div>
                <div className="kv-value">
                  {status.deviceName} ({status.model})
                </div>
              </div>
              <div className="kv-item">
                <div className="kv-label">Loaded Model</div>
                <div className="kv-value">{status.loadedModel ?? "None"}</div>
              </div>
              <div className="kv-item">
                <div className="kv-label">Available RAM</div>
                <div className="kv-value">
                  {status.availMemMb} / {status.totalRamMb} MB
                </div>
              </div>
              <div className="kv-item">
                <div className="kv-label">Battery &amp; Thermal</div>
                <div className="kv-value">
                  {status.batteryPercent}% · {status.batteryTempC.toFixed(1)}°C (
                  {status.thermalStatus})
                </div>
              </div>
              <div className="kv-item">
                <div className="kv-label">Backend / Max Tokens</div>
                <div className="kv-value">
                  {status.defaultBackend} · {status.recommendedMaxTokens}
                </div>
              </div>
              <div className="kv-item">
                <div className="kv-label">Supported v1 Tasks</div>
                <div className="kv-value">{status.supportedTasks.join(", ") || "None"}</div>
              </div>
              {status.batteryOptimized && (
                <div
                  className="warning-banner"
                  style={{
                    gridColumn: "1 / -1",
                    display: "flex",
                    alignItems: "center",
                    justifyContent: "space-between",
                    gap: "12px",
                    flexWrap: "wrap",
                  }}
                >
                  <span style={{ flex: "1 1 260px" }}>
                    Phone battery optimization is active — Doze may throttle background inference
                    when unplugged. Exempt in Phone Settings or via ADB:
                    <code style={{ marginLeft: 6 }}>
                      {"adb -d shell dumpsys deviceidle whitelist +com.edgelink.app"}
                    </code>
                  </span>
                  <button
                    type="button"
                    className="m3-btn outlined sm"
                    onClick={() => {
                      void navigator.clipboard?.writeText(
                        "adb -d shell dumpsys deviceidle whitelist +com.edgelink.app",
                      );
                      setCopiedDozeCmd(true);
                      window.setTimeout(() => setCopiedDozeCmd(false), 1800);
                    }}
                  >
                    {copiedDozeCmd ? <Check size={14} /> : <Copy size={14} />}
                    {copiedDozeCmd ? "Copied" : "Copy"}
                  </button>
                </div>
              )}
            </div>
          ) : (
            <p className="muted" style={{ margin: 0 }}>
              {currentPhase === "waiting_for_device"
                ? "Plug in your phone via USB with USB debugging enabled."
                : currentPhase === "waiting_for_handshake"
                  ? "Waiting for ServerService on the phone to send a pairing request on 127.0.0.1:9000."
                  : currentPhase === "awaiting_approval"
                    ? "Confirm the 6-digit pairing code above to issue an in-memory session token."
                    : "Connect and pair to view live phone telemetry from /api/status."}
            </p>
          )}
        </section>
      </div>

      <section className="m3-card">
        <div className="card-header">
          <h2 className="card-title">
            <Cpu size={18} />
            Trusted Devices (Always Allow)
          </h2>
          <span className="status-chip neutral">
            {snapshot?.trustedDevices.length ?? 0} saved
          </span>
        </div>

        {snapshot && snapshot.trustedDevices.length > 0 ? (
          <div className="list-stack">
            {snapshot.trustedDevices.map((dev) => (
              <div key={dev.deviceId} className="list-row">
                <div>
                  <div style={{ fontWeight: 600, fontSize: 14 }}>
                    {dev.deviceName} ({dev.model})
                  </div>
                  <div className="muted">Device ID: {dev.deviceId}</div>
                </div>
                <button
                  className="m3-btn danger-tonal sm"
                  type="button"
                  onClick={() => onForgetDevice(dev.deviceId)}
                  disabled={busyAction !== null}
                >
                  <Trash2 size={14} />
                  Forget device
                </button>
              </div>
            ))}
          </div>
        ) : (
          <p className="muted" style={{ margin: 0 }}>
            No trusted devices saved. Devices are only remembered when you explicitly choose
            &ldquo;Always allow this device&rdquo;.
          </p>
        )}
      </section>
    </div>
  );
};
