use std::ffi::{CStr, CString};
use std::os::raw::c_char;

use kestrel_display_bridge::{android_keycode_to_evdev, build_display_geometry};
use kestrel_runtime::{DoctorReport, HardwareProbeInput};
use kestrel_term_core::TerminalEngine;

fn to_c_string(s: String) -> *mut c_char {
    CString::new(s)
        .unwrap_or_else(|_| CString::new("{}").unwrap())
        .into_raw()
}

/// Returns the Kestrel Rust core version string. Caller must free with `kestrel_free_cstr`.
#[no_mangle]
pub extern "C" fn kestrel_core_version() -> *mut c_char {
    to_c_string(env!("CARGO_PKG_VERSION").to_string())
}

/// Evaluates a JSON-encoded `HardwareProbeInput` and returns a JSON-encoded `DoctorReport`.
///
/// # Safety
/// `probe_json` must be a valid NUL-terminated UTF-8 C string.
#[no_mangle]
pub unsafe extern "C" fn kestrel_evaluate_doctor_json(probe_json: *const c_char) -> *mut c_char {
    if probe_json.is_null() {
        return to_c_string(r#"{"error":"null probe_json"}"#.to_string());
    }
    let raw = match CStr::from_ptr(probe_json).to_str() {
        Ok(s) => s,
        Err(_) => return to_c_string(r#"{"error":"invalid utf8"}"#.to_string()),
    };
    match serde_json::from_str::<HardwareProbeInput>(raw) {
        Ok(input) => {
            let report = DoctorReport::evaluate(&input);
            let out = serde_json::to_string(&report).unwrap_or_else(|_| "{}".into());
            to_c_string(out)
        }
        Err(e) => to_c_string(format!(r#"{{"error":"{e}"}}"#)),
    }
}

/// Creates a native 120Hz terminal engine instance.
#[no_mangle]
pub extern "C" fn kestrel_term_create(cols: u32, rows: u32) -> *mut TerminalEngine {
    Box::into_raw(Box::new(TerminalEngine::new(cols as usize, rows as usize)))
}

/// Feeds raw PTY bytes into a terminal engine instance.
///
/// # Safety
/// `handle` must be a valid pointer from `kestrel_term_create`, and `data` must point to `len` valid bytes.
#[no_mangle]
pub unsafe extern "C" fn kestrel_term_feed(
    handle: *mut TerminalEngine,
    data: *const u8,
    len: usize,
) {
    if handle.is_null() || data.is_null() || len == 0 {
        return;
    }
    let term = &mut *handle;
    let slice = std::slice::from_raw_parts(data, len);
    term.feed_bytes(slice);
}

/// Resizes a terminal engine instance.
///
/// # Safety
/// `handle` must be valid.
#[no_mangle]
pub unsafe extern "C" fn kestrel_term_resize(
    handle: *mut TerminalEngine,
    cols: u32,
    rows: u32,
) {
    if handle.is_null() {
        return;
    }
    (&mut *handle).resize(cols as usize, rows as usize);
}

/// Captures a JSON snapshot of dirty rows & terminal grid state.
///
/// # Safety
/// `handle` must be valid.
#[no_mangle]
pub unsafe extern "C" fn kestrel_term_snapshot_json(handle: *mut TerminalEngine) -> *mut c_char {
    if handle.is_null() {
        return to_c_string("{}".to_string());
    }
    let snap = (&mut *handle).take_snapshot();
    to_c_string(serde_json::to_string(&snap).unwrap_or_else(|_| "{}".into()))
}

/// Destroys a terminal engine instance.
///
/// # Safety
/// `handle` must be a valid pointer from `kestrel_term_create` and not freed previously.
#[no_mangle]
pub unsafe extern "C" fn kestrel_term_destroy(handle: *mut TerminalEngine) {
    if !handle.is_null() {
        drop(Box::from_raw(handle));
    }
}

/// Maps an Android KeyEvent keycode to Linux evdev keycode (-1 if unmapped).
#[no_mangle]
pub extern "C" fn kestrel_map_keycode(android_keycode: i32) -> i32 {
    android_keycode_to_evdev(android_keycode)
        .map(|k| k as i32)
        .unwrap_or(-1)
}

/// Computes recommended Plasma 6 Wayland scale factor for an internal or external display.
#[no_mangle]
pub extern "C" fn kestrel_display_recommended_scale(
    width: u32,
    height: u32,
    dpi: u32,
    is_external: bool,
) -> f32 {
    build_display_geometry(0, width, height, 60, dpi, is_external).scale_factor
}

/// Frees a C string returned by Kestrel FFI functions.
///
/// # Safety
/// `ptr` must have been returned by a `kestrel_*` function.
#[no_mangle]
pub unsafe extern "C" fn kestrel_free_cstr(ptr: *mut c_char) {
    if !ptr.is_null() {
        drop(CString::from_raw(ptr));
    }
}
