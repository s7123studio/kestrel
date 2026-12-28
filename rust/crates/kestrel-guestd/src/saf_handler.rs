use std::fs;
use std::io::{Read, Seek, SeekFrom, Write};
use std::path::{Path, PathBuf};
use std::time::UNIX_EPOCH;

use kestrel_proto::{SafEntry, SafRequest, SafResponse};

fn safe_resolve(root: &Path, req_path: &str) -> Result<PathBuf, String> {
    let trimmed = req_path.trim_start_matches('/');
    let candidate = root.join(trimmed);
    for comp in Path::new(trimmed).components() {
        if matches!(comp, std::path::Component::ParentDir) {
            return Err("path traversal ('..') is forbidden".into());
        }
    }
    Ok(candidate)
}

fn metadata_to_entry(root: &Path, full: &Path) -> Result<SafEntry, String> {
    let meta = fs::metadata(full).map_err(|e| e.to_string())?;
    let rel = full
        .strip_prefix(root)
        .unwrap_or(full)
        .to_string_lossy()
        .replace('\\', "/");
    let name = full
        .file_name()
        .map(|s| s.to_string_lossy().into_owned())
        .unwrap_or_else(|| "/".into());
    let modified_epoch_ms = meta
        .modified()
        .ok()
        .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0);

    Ok(SafEntry {
        path: format!("/{}", rel.trim_start_matches('/')),
        name,
        is_dir: meta.is_dir(),
        size_bytes: meta.len(),
        modified_epoch_ms,
        unix_mode: if meta.is_dir() { 0o755 } else { 0o644 },
    })
}

/// Handles Android DocumentsProvider (SAF) filesystem operations inside a sandboxed guest root.
pub fn handle_saf_request(root: &Path, req: &SafRequest) -> SafResponse {
    let mut resp = SafResponse {
        req_id: req.req_id,
        ok: false,
        error: String::new(),
        entries: Vec::new(),
        data: Vec::new(),
        bytes_written: 0,
    };

    let target = match safe_resolve(root, &req.path) {
        Ok(p) => p,
        Err(e) => {
            resp.error = e;
            return resp;
        }
    };

    match req.op.as_str() {
        "stat" => match metadata_to_entry(root, &target) {
            Ok(entry) => {
                resp.ok = true;
                resp.entries.push(entry);
            }
            Err(e) => resp.error = e,
        },
        "list" => match fs::read_dir(&target) {
            Ok(rd) => {
                for item in rd.flatten() {
                    if let Ok(entry) = metadata_to_entry(root, &item.path()) {
                        resp.entries.push(entry);
                    }
                }
                resp.ok = true;
            }
            Err(e) => resp.error = e.to_string(),
        },
        "read" => match fs::File::open(&target) {
            Ok(mut f) => {
                if let Err(e) = f.seek(SeekFrom::Start(req.offset)) {
                    resp.error = e.to_string();
                    return resp;
                }
                let max_len = (req.length as usize).clamp(1, 4 * 1024 * 1024);
                let mut buf = vec![0u8; max_len];
                match f.read(&mut buf) {
                    Ok(n) => {
                        buf.truncate(n);
                        resp.data = buf;
                        resp.ok = true;
                    }
                    Err(e) => resp.error = e.to_string(),
                }
            }
            Err(e) => resp.error = e.to_string(),
        },
        "write" => match fs::OpenOptions::new()
            .create(true)
            .truncate(true)
            .write(true)
            .open(&target)
        {
            Ok(mut f) => {
                if let Err(e) = f.seek(SeekFrom::Start(req.offset)) {
                    resp.error = e.to_string();
                    return resp;
                }
                match f.write_all(&req.data) {
                    Ok(()) => {
                        resp.bytes_written = req.data.len() as u64;
                        resp.ok = true;
                    }
                    Err(e) => resp.error = e.to_string(),
                }
            }
            Err(e) => resp.error = e.to_string(),
        },
        "mkdir" => match fs::create_dir_all(&target) {
            Ok(()) => resp.ok = true,
            Err(e) => resp.error = e.to_string(),
        },
        "delete" => {
            let res = if target.is_dir() {
                fs::remove_dir_all(&target)
            } else {
                fs::remove_file(&target)
            };
            match res {
                Ok(()) => resp.ok = true,
                Err(e) => resp.error = e.to_string(),
            }
        }
        "rename" => match safe_resolve(root, &req.target_path) {
            Ok(dst) => match fs::rename(&target, &dst) {
                Ok(()) => resp.ok = true,
                Err(e) => resp.error = e.to_string(),
            },
            Err(e) => resp.error = e,
        },
        other => resp.error = format!("unsupported SAF op: {other}"),
    }

    resp
}
