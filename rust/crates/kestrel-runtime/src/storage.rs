use std::fs;
use std::path::{Path, PathBuf};

use chrono::{DateTime, Utc};
use kestrel_proto::BackendTier;
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use thiserror::Error;
use uuid::Uuid;

#[derive(Debug, Error)]
pub enum StorageError {
    #[error("io error: {0}")]
    Io(#[from] std::io::Error),
    #[error("json serialization error: {0}")]
    Json(#[from] serde_json::Error),
    #[error("snapshot not found: {0}")]
    SnapshotNotFound(String),
    #[error("checksum mismatch: expected {expected}, got {actual}")]
    ChecksumMismatch { expected: String, actual: String },
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ImageMirror {
    pub name: String,
    pub region: String,
    pub url: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ImageManifest {
    pub distro: String,
    pub release: String,
    pub arch: String,
    pub version: String,
    pub desktop_env: String,
    pub page_size_aligned_kb: u32,
    pub rootfs_sha256: String,
    pub rootfs_size_bytes: u64,
    pub apt_repo_url: String,
    pub mirrors: Vec<ImageMirror>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SnapshotInfo {
    pub id: String,
    pub name: String,
    pub created_at: DateTime<Utc>,
    pub backend_tier: BackendTier,
    pub base_image_version: String,
    pub delta_path: String,
    pub size_bytes: u64,
    pub note: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct InstanceMetadata {
    pub instance_id: String,
    pub name: String,
    pub active_tier: BackendTier,
    pub image_version: String,
    pub created_at: DateTime<Utc>,
    pub rootfs_path: String,
    pub home_volume_path: String,
    pub snapshots: Vec<SnapshotInfo>,
}

/// Manages Kestrel's dual-volume layout (writable rootfs + independent persistent /home)
/// and native snapshot / factory-reset-keep-home workflows.
pub struct StorageManager {
    instance_dir: PathBuf,
}

impl StorageManager {
    pub fn new(instance_dir: impl Into<PathBuf>) -> Self {
        Self {
            instance_dir: instance_dir.into(),
        }
    }

    pub fn instance_dir(&self) -> &Path {
        &self.instance_dir
    }

    pub fn meta_path(&self) -> PathBuf {
        self.instance_dir.join("meta.json")
    }

    pub fn rootfs_dir(&self) -> PathBuf {
        self.instance_dir.join("rootfs")
    }

    pub fn home_dir(&self) -> PathBuf {
        self.instance_dir.join("home")
    }

    pub fn snapshots_dir(&self) -> PathBuf {
        self.instance_dir.join("snapshots")
    }

    pub fn init_instance(
        &self,
        name: &str,
        tier: BackendTier,
        image_version: &str,
    ) -> Result<InstanceMetadata, StorageError> {
        fs::create_dir_all(self.rootfs_dir())?;
        fs::create_dir_all(self.home_dir())?;
        fs::create_dir_all(self.snapshots_dir())?;

        // Seed marker in rootfs & persistent /home so reset tests can verify separation
        let rootfs_marker = self.rootfs_dir().join("etc_kestrel_version");
        if !rootfs_marker.exists() {
            fs::write(
                &rootfs_marker,
                format!("kestrel-debian-13:{image_version}\n"),
            )?;
        }
        let home_marker = self.home_dir().join(".kestrel_home_volume");
        if !home_marker.exists() {
            fs::write(&home_marker, "persistent-home-volume\n")?;
        }

        let meta = InstanceMetadata {
            instance_id: Uuid::new_v4().to_string(),
            name: name.to_string(),
            active_tier: tier,
            image_version: image_version.to_string(),
            created_at: Utc::now(),
            rootfs_path: self.rootfs_dir().to_string_lossy().into_owned(),
            home_volume_path: self.home_dir().to_string_lossy().into_owned(),
            snapshots: Vec::new(),
        };
        self.save_meta(&meta)?;
        Ok(meta)
    }

    pub fn load_meta(&self) -> Result<InstanceMetadata, StorageError> {
        let raw = fs::read_to_string(self.meta_path())?;
        Ok(serde_json::from_str(&raw)?)
    }

    pub fn save_meta(&self, meta: &InstanceMetadata) -> Result<(), StorageError> {
        let json = serde_json::to_string_pretty(meta)?;
        fs::write(self.meta_path(), json)?;
        Ok(())
    }

    /// Creates a layered snapshot of the writable rootfs state (never touching /home).
    pub fn create_snapshot(&self, name: &str, note: &str) -> Result<SnapshotInfo, StorageError> {
        let mut meta = self.load_meta()?;
        let snap_id = format!("snap_{}", Uuid::new_v4().simple());
        let snap_dir = self.snapshots_dir().join(&snap_id);
        fs::create_dir_all(&snap_dir)?;

        let size_bytes = copy_dir_recursive(&self.rootfs_dir(), &snap_dir)?;
        let info = SnapshotInfo {
            id: snap_id,
            name: name.to_string(),
            created_at: Utc::now(),
            backend_tier: meta.active_tier,
            base_image_version: meta.image_version.clone(),
            delta_path: snap_dir.to_string_lossy().into_owned(),
            size_bytes,
            note: note.to_string(),
        };
        meta.snapshots.push(info.clone());
        self.save_meta(&meta)?;
        Ok(info)
    }

    /// Instant rollback of rootfs to a prior snapshot while keeping /home untouched.
    pub fn rollback_snapshot(&self, snapshot_id: &str) -> Result<SnapshotInfo, StorageError> {
        let meta = self.load_meta()?;
        let snap = meta
            .snapshots
            .iter()
            .find(|s| s.id == snapshot_id)
            .cloned()
            .ok_or_else(|| StorageError::SnapshotNotFound(snapshot_id.to_string()))?;

        let rootfs = self.rootfs_dir();
        if rootfs.exists() {
            fs::remove_dir_all(&rootfs)?;
        }
        fs::create_dir_all(&rootfs)?;
        copy_dir_recursive(Path::new(&snap.delta_path), &rootfs)?;
        Ok(snap)
    }

    /// 1-click "Factory Reset OS (Keep /home)": wipes writable rootfs and restores base state
    /// while leaving the independent /home volume completely untouched.
    pub fn factory_reset_keep_home(
        &self,
        base_image_version: &str,
    ) -> Result<InstanceMetadata, StorageError> {
        let mut meta = self.load_meta()?;
        let rootfs = self.rootfs_dir();
        if rootfs.exists() {
            fs::remove_dir_all(&rootfs)?;
        }
        fs::create_dir_all(&rootfs)?;
        fs::write(
            rootfs.join("etc_kestrel_version"),
            format!("kestrel-debian-13:{base_image_version}\n"),
        )?;
        meta.image_version = base_image_version.to_string();
        self.save_meta(&meta)?;
        Ok(meta)
    }

    pub fn delete_snapshot(&self, snapshot_id: &str) -> Result<(), StorageError> {
        let mut meta = self.load_meta()?;
        let pos = meta
            .snapshots
            .iter()
            .position(|s| s.id == snapshot_id)
            .ok_or_else(|| StorageError::SnapshotNotFound(snapshot_id.to_string()))?;
        let removed = meta.snapshots.remove(pos);
        let p = PathBuf::from(&removed.delta_path);
        if p.exists() {
            fs::remove_dir_all(p)?;
        }
        self.save_meta(&meta)?;
        Ok(())
    }

    pub fn verify_sha256(file_path: &Path, expected_hex: &str) -> Result<(), StorageError> {
        let data = fs::read(file_path)?;
        let actual = hex::encode(Sha256::digest(&data));
        if actual.eq_ignore_ascii_case(expected_hex) {
            Ok(())
        } else {
            Err(StorageError::ChecksumMismatch {
                expected: expected_hex.to_string(),
                actual,
            })
        }
    }
}

fn copy_dir_recursive(src: &Path, dst: &Path) -> Result<u64, std::io::Error> {
    let mut total_bytes = 0u64;
    for entry in fs::read_dir(src)? {
        let entry = entry?;
        let ty = entry.file_type()?;
        let dest_path = dst.join(entry.file_name());
        if ty.is_dir() {
            fs::create_dir_all(&dest_path)?;
            total_bytes += copy_dir_recursive(&entry.path(), &dest_path)?;
        } else {
            total_bytes += fs::copy(entry.path(), dest_path)?;
        }
    }
    Ok(total_bytes)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn snapshot_rollback_and_factory_reset_preserve_home() {
        let tmp = std::env::temp_dir().join(format!("kestrel_storage_test_{}", Uuid::new_v4()));
        let mgr = StorageManager::new(&tmp);
        mgr.init_instance("default", BackendTier::AvfFull, "1.0.0")
            .unwrap();

        // User writes personal file into /home and installs a config into rootfs
        let user_code = mgr.home_dir().join("main.rs");
        fs::write(&user_code, "fn main() { println!(\"safe\"); }").unwrap();
        let etc_cfg = mgr.rootfs_dir().join("custom.conf");
        fs::write(&etc_cfg, "version=1").unwrap();

        // Take snapshot
        let snap = mgr
            .create_snapshot("clean-plasma6", "Before apt upgrade")
            .unwrap();

        // Break rootfs
        fs::write(&etc_cfg, "BROKEN_CONFIG").unwrap();
        assert_eq!(fs::read_to_string(&etc_cfg).unwrap(), "BROKEN_CONFIG");

        // Rollback snapshot -> rootfs restored, /home untouched
        mgr.rollback_snapshot(&snap.id).unwrap();
        assert_eq!(fs::read_to_string(&etc_cfg).unwrap(), "version=1");
        assert!(user_code.exists());

        // Factory reset -> custom.conf gone, /home/main.rs still intact
        mgr.factory_reset_keep_home("1.0.1").unwrap();
        assert!(!etc_cfg.exists());
        assert_eq!(
            fs::read_to_string(&user_code).unwrap(),
            "fn main() { println!(\"safe\"); }"
        );

        let _ = fs::remove_dir_all(&tmp);
    }
}
