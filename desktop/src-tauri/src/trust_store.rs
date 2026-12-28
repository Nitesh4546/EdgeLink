use crate::models::TrustedDevice;
use std::fs;
use std::path::PathBuf;
use std::sync::Mutex;
use std::time::{SystemTime, UNIX_EPOCH};

pub struct TrustStore {
    file_path: PathBuf,
    devices: Mutex<Vec<TrustedDevice>>,
}

impl TrustStore {
    pub fn load(config_dir: PathBuf) -> Self {
        let file_path = config_dir.join("trusted_devices.json");
        let devices = Self::read_from_disk(&file_path);
        Self {
            file_path,
            devices: Mutex::new(devices),
        }
    }

    fn read_from_disk(path: &PathBuf) -> Vec<TrustedDevice> {
        let Ok(raw) = fs::read_to_string(path) else {
            return Vec::new();
        };
        serde_json::from_str::<Vec<TrustedDevice>>(&raw).unwrap_or_default()
    }

    fn write_to_disk(&self, devices: &[TrustedDevice]) -> Result<(), String> {
        if let Some(parent) = self.file_path.parent() {
            fs::create_dir_all(parent)
                .map_err(|e| format!("Failed to create config dir: {e}"))?;
        }
        let payload = serde_json::to_string_pretty(devices)
            .map_err(|e| format!("Failed to serialize trusted devices: {e}"))?;
        let tmp_path = self.file_path.with_extension("json.tmp");
        fs::write(&tmp_path, payload)
            .map_err(|e| format!("Failed to write trusted devices temp file: {e}"))?;
        fs::rename(&tmp_path, &self.file_path)
            .map_err(|e| format!("Failed to save trusted devices file: {e}"))?;
        Ok(())
    }

    pub fn is_trusted(&self, device_id: &str) -> bool {
        let guard = self.devices.lock().expect("trust store mutex poisoned");
        guard.iter().any(|d| d.device_id == device_id)
    }

    pub fn list(&self) -> Vec<TrustedDevice> {
        let guard = self.devices.lock().expect("trust store mutex poisoned");
        guard.clone()
    }

    pub fn trust_device(
        &self,
        device_id: String,
        device_name: String,
        model: String,
    ) -> Result<(), String> {
        let mut guard = self.devices.lock().expect("trust store mutex poisoned");
        let now_ms = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|d| d.as_millis() as u64)
            .unwrap_or(0);

        if let Some(existing) = guard.iter_mut().find(|d| d.device_id == device_id) {
            existing.device_name = device_name;
            existing.model = model;
        } else {
            guard.push(TrustedDevice {
                device_id,
                device_name,
                model,
                added_at_ms: now_ms,
            });
        }
        self.write_to_disk(&guard)
    }

    pub fn forget_device(&self, device_id: &str) -> Result<bool, String> {
        let mut guard = self.devices.lock().expect("trust store mutex poisoned");
        let before = guard.len();
        guard.retain(|d| d.device_id != device_id);
        let removed = guard.len() != before;
        if removed {
            self.write_to_disk(&guard)?;
        }
        Ok(removed)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::{SystemTime, UNIX_EPOCH};

    fn temp_dir(name: &str) -> PathBuf {
        let nanos = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap()
            .as_nanos();
        let dir = std::env::temp_dir().join(format!("edge-gallery-trust-test-{name}-{nanos}"));
        fs::create_dir_all(&dir).unwrap();
        dir
    }

    #[test]
    fn trust_persist_and_forget() {
        let dir = temp_dir("persist");
        let store = TrustStore::load(dir.clone());
        assert!(!store.is_trusted("dev-1"));

        store
            .trust_device(
                "dev-1".to_string(),
                "Samsung SM-A226B".to_string(),
                "SM-A226B".to_string(),
            )
            .unwrap();
        assert!(store.is_trusted("dev-1"));

        let reloaded = TrustStore::load(dir.clone());
        assert!(reloaded.is_trusted("dev-1"));
        assert_eq!(reloaded.list().len(), 1);

        assert!(reloaded.forget_device("dev-1").unwrap());
        assert!(!reloaded.is_trusted("dev-1"));
        assert!(TrustStore::load(dir.clone()).list().is_empty());

        let _ = fs::remove_dir_all(&dir);
    }
}
