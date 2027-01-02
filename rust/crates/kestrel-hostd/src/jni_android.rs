use jni::objects::{JByteArray, JClass, JObject, JObjectArray, JString};
use jni::sys::{jboolean, jbyteArray, jfloat, jint, jintArray, jlong, jstring};
use jni::JNIEnv;

use kestrel_display_bridge::{android_keycode_to_evdev, build_display_geometry};
use kestrel_guestd::metrics::collect_system_metrics;
use kestrel_proto::OperatingMode;
use kestrel_runtime::{DoctorReport, HardwareProbeInput};
use kestrel_term_core::TerminalEngine;

use crate::display_surface::NativeDisplayBridge;
use crate::pty;

#[no_mangle]
pub extern "system" fn Java_dev_kestrel_linux_bridge_KestrelNativeBridge_nativeCoreVersion(
    env: JNIEnv,
    _class: JClass,
) -> jstring {
    env.new_string(format!("{} (rust-16kb-native)", env!("CARGO_PKG_VERSION")))
        .expect("alloc java string")
        .into_raw()
}

#[no_mangle]
pub extern "system" fn Java_dev_kestrel_linux_bridge_KestrelNativeBridge_nativeEvaluateDoctor(
    mut env: JNIEnv,
    _class: JClass,
    probe_json: JString,
) -> jstring {
    let input_str: String = env
        .get_string(&probe_json)
        .map(|s| s.into())
        .unwrap_or_default();

    let out = match serde_json::from_str::<HardwareProbeInput>(&input_str) {
        Ok(input) => {
            let report = DoctorReport::evaluate(&input);
            serde_json::to_string(&report).unwrap_or_else(|_| "{}".into())
        }
        Err(e) => format!(r#"{{"error":"{e}"}}"#),
    };

    env.new_string(out).expect("alloc java string").into_raw()
}

#[no_mangle]
pub extern "system" fn Java_dev_kestrel_linux_bridge_KestrelNativeBridge_nativeMapKeycode(
    _env: JNIEnv,
    _class: JClass,
    android_keycode: jint,
) -> jint {
    android_keycode_to_evdev(android_keycode)
        .map(|k| k as jint)
        .unwrap_or(-1)
}

#[no_mangle]
pub extern "system" fn Java_dev_kestrel_linux_bridge_KestrelNativeBridge_nativeRecommendedScale(
    _env: JNIEnv,
    _class: JClass,
    width: jint,
    height: jint,
    dpi: jint,
    is_external: jboolean,
) -> jfloat {
    build_display_geometry(
        0,
        width.max(1) as u32,
        height.max(1) as u32,
        60,
        dpi.max(1) as u32,
        is_external != 0,
    )
    .scale_factor
}

fn read_string_array(env: &mut JNIEnv, arr: &JObjectArray) -> Vec<String> {
    let len = env.get_array_length(arr).unwrap_or(0);
    let mut out = Vec::with_capacity(len.max(0) as usize);
    for i in 0..len {
        if let Ok(obj) = env.get_object_array_element(arr, i) {
            let jstr = JString::from(obj);
            if let Ok(s) = env.get_string(&jstr) {
                out.push(s.into());
            };
        }
    }
    out
}

#[no_mangle]
pub extern "system" fn Java_dev_kestrel_linux_bridge_KestrelNativeBridge_nativePtySpawn(
    mut env: JNIEnv,
    _class: JClass,
    executable: JString,
    args: JObjectArray,
    env_vars: JObjectArray,
    cwd: JString,
    cols: jint,
    rows: jint,
) -> jint {
    let exe: String = env
        .get_string(&executable)
        .map(|s| s.into())
        .unwrap_or_default();
    let cwd_str: String = env
        .get_string(&cwd)
        .map(|s| s.into())
        .unwrap_or_else(|_| "/".into());
    let arg_vec = read_string_array(&mut env, &args);
    let env_vec = read_string_array(&mut env, &env_vars);

    pty::spawn_pty(
        &exe,
        &arg_vec,
        &env_vec,
        &cwd_str,
        cols.max(20) as u16,
        rows.max(5) as u16,
    )
    .unwrap_or(-1)
}

#[no_mangle]
pub extern "system" fn Java_dev_kestrel_linux_bridge_KestrelNativeBridge_nativePtyRead(
    env: JNIEnv,
    _class: JClass,
    session_id: jint,
    max_bytes: jint,
) -> jbyteArray {
    match pty::read_pty(session_id, max_bytes.max(64) as usize) {
        Some(bytes) => env
            .byte_array_from_slice(&bytes)
            .map(|a| a.into_raw())
            .unwrap_or(std::ptr::null_mut()),
        None => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_kestrel_linux_bridge_KestrelNativeBridge_nativePtyWrite(
    env: JNIEnv,
    _class: JClass,
    session_id: jint,
    data: JByteArray,
) -> jboolean {
    match env.convert_byte_array(data) {
        Ok(bytes) => {
            if pty::write_pty(session_id, &bytes) {
                1
            } else {
                0
            }
        }
        Err(_) => 0,
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_kestrel_linux_bridge_KestrelNativeBridge_nativePtyResize(
    _env: JNIEnv,
    _class: JClass,
    session_id: jint,
    cols: jint,
    rows: jint,
) -> jboolean {
    if pty::resize_pty(session_id, cols.max(20) as u16, rows.max(5) as u16) {
        1
    } else {
        0
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_kestrel_linux_bridge_KestrelNativeBridge_nativePtyClose(
    _env: JNIEnv,
    _class: JClass,
    session_id: jint,
) {
    pty::close_pty(session_id);
}

// --- Native 120Hz VTE Terminal Grid Engine JNI ---

#[no_mangle]
pub extern "system" fn Java_dev_kestrel_linux_bridge_KestrelNativeBridge_nativeTermCreate(
    _env: JNIEnv,
    _class: JClass,
    cols: jint,
    rows: jint,
) -> jlong {
    let ptr = Box::into_raw(Box::new(TerminalEngine::new(
        cols.max(20) as usize,
        rows.max(5) as usize,
    )));
    ptr as jlong
}

#[no_mangle]
pub extern "system" fn Java_dev_kestrel_linux_bridge_KestrelNativeBridge_nativeTermFeed(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    data: JByteArray,
) {
    if handle == 0 {
        return;
    }
    if let Ok(bytes) = env.convert_byte_array(data) {
        let engine = unsafe { &mut *(handle as *mut TerminalEngine) };
        engine.feed_bytes(&bytes);
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_kestrel_linux_bridge_KestrelNativeBridge_nativeTermTakeResponses(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jbyteArray {
    if handle == 0 {
        return std::ptr::null_mut();
    }
    let engine = unsafe { &mut *(handle as *mut TerminalEngine) };
    let resp = engine.take_pending_responses();
    if resp.is_empty() {
        return std::ptr::null_mut();
    }
    match env.byte_array_from_slice(&resp) {
        Ok(arr) => arr.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_kestrel_linux_bridge_KestrelNativeBridge_nativeTermResize(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    cols: jint,
    rows: jint,
) {
    if handle == 0 {
        return;
    }
    let engine = unsafe { &mut *(handle as *mut TerminalEngine) };
    engine.resize(cols.max(20) as usize, rows.max(5) as usize);
}

#[no_mangle]
pub extern "system" fn Java_dev_kestrel_linux_bridge_KestrelNativeBridge_nativeTermSnapshotJson(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jstring {
    if handle == 0 {
        return env.new_string("{}").unwrap().into_raw();
    }
    let engine = unsafe { &mut *(handle as *mut TerminalEngine) };
    let snap = engine.take_snapshot();
    let json = serde_json::to_string(&snap).unwrap_or_else(|_| "{}".into());
    env.new_string(json).unwrap().into_raw()
}

#[no_mangle]
pub extern "system" fn Java_dev_kestrel_linux_bridge_KestrelNativeBridge_nativeTermRenderFrame(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jintArray {
    if handle == 0 {
        return std::ptr::null_mut();
    }
    let engine = unsafe { &*(handle as *const TerminalEngine) };
    let frame = engine.pack_render_frame_i32();
    match env.new_int_array(frame.len() as i32) {
        Ok(arr) => {
            let _ = env.set_int_array_region(&arr, 0, &frame);
            arr.into_raw()
        }
        Err(_) => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_kestrel_linux_bridge_KestrelNativeBridge_nativeCollectMetricsJson(
    env: JNIEnv,
    _class: JClass,
    is_headless: jboolean,
) -> jstring {
    let mode = if is_headless != 0 {
        OperatingMode::Headless
    } else {
        OperatingMode::Desktop
    };
    let m = collect_system_metrics(mode, 0);
    let json = serde_json::to_string(&m).unwrap_or_else(|_| "{}".into());
    env.new_string(json).expect("alloc java string").into_raw()
}

#[no_mangle]
pub extern "system" fn Java_dev_kestrel_linux_bridge_KestrelNativeBridge_nativeTermDestroy(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    if handle != 0 {
        unsafe {
            drop(Box::from_raw(handle as *mut TerminalEngine));
        }
    }
}

// --- Zero-VNC ANativeWindow Shared-Memory Desktop Display Bridge ---

#[no_mangle]
pub extern "system" fn Java_dev_kestrel_linux_bridge_KestrelNativeBridge_nativeDisplayAttach(
    mut env: JNIEnv,
    _class: JClass,
    surface: JObject,
    shm_path: JString,
) -> jlong {
    let path: String = env
        .get_string(&shm_path)
        .map(|s| s.into())
        .unwrap_or_default();
    let raw_env = env.get_raw() as *mut std::ffi::c_void;
    let raw_surface = surface.as_raw() as *mut std::ffi::c_void;
    match unsafe { NativeDisplayBridge::attach(raw_env, raw_surface, path) } {
        Some(bridge) => Box::into_raw(Box::new(bridge)) as jlong,
        None => 0,
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_kestrel_linux_bridge_KestrelNativeBridge_nativeDisplayBlit(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jint {
    if handle == 0 {
        return -1;
    }
    let bridge = unsafe { &mut *(handle as *mut NativeDisplayBridge) };
    bridge.blit_frame()
}

#[no_mangle]
pub extern "system" fn Java_dev_kestrel_linux_bridge_KestrelNativeBridge_nativeDisplayDimensions(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jlong {
    if handle == 0 {
        return 0;
    }
    let bridge = unsafe { &*(handle as *const NativeDisplayBridge) };
    let (w, h) = bridge.dimensions();
    ((w as u64) << 32 | (h as u64)) as jlong
}

#[no_mangle]
pub extern "system" fn Java_dev_kestrel_linux_bridge_KestrelNativeBridge_nativeDisplayDetach(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    if handle != 0 {
        unsafe {
            drop(Box::from_raw(handle as *mut NativeDisplayBridge));
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_kestrel_linux_bridge_KestrelNativeBridge_nativeTermScroll(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    delta_lines: jint,
) -> jint {
    if handle == 0 {
        return 0;
    }
    let engine = unsafe { &mut *(handle as *mut TerminalEngine) };
    engine.scroll_view(delta_lines) as jint
}

#[no_mangle]
pub extern "system" fn Java_dev_kestrel_linux_bridge_KestrelNativeBridge_nativeTermResetScroll(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    if handle == 0 {
        return;
    }
    let engine = unsafe { &mut *(handle as *mut TerminalEngine) };
    engine.reset_scroll_view();
}

#[no_mangle]
pub extern "system" fn Java_dev_kestrel_linux_bridge_KestrelNativeBridge_nativeCaptureShmArgb(
    mut env: JNIEnv,
    _class: JClass,
    shm_path: JString,
    max_w: jint,
    max_h: jint,
) -> jintArray {
    let path: String = env
        .get_string(&shm_path)
        .map(|s| s.into())
        .unwrap_or_default();
    let Some(argb) =
        crate::display_surface::capture_shm_argb(&path, max_w.max(0) as u32, max_h.max(0) as u32)
    else {
        return std::ptr::null_mut();
    };
    match env.new_int_array(argb.len() as i32) {
        Ok(arr) => {
            let _ = env.set_int_array_region(&arr, 0, &argb);
            arr.into_raw()
        }
        Err(_) => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_kestrel_linux_bridge_KestrelNativeBridge_nativeListListeningPorts(
    env: JNIEnv,
    _class: JClass,
) -> jintArray {
    let mut ports = std::collections::BTreeSet::<i32>::new();
    for path in ["/proc/net/tcp", "/proc/net/tcp6"] {
        if let Ok(content) = std::fs::read_to_string(path) {
            for line in content.lines().skip(1) {
                let cols: Vec<&str> = line.split_whitespace().collect();
                if cols.len() >= 4 && cols[3] == "0A" {
                    if let Some((_, hex_port)) = cols[1].split_once(':') {
                        if let Ok(p) = u16::from_str_radix(hex_port, 16) {
                            let pi = p as i32;
                            // Filter internal Kestrel IPC/audio/xinput & adb daemon ports
                            if pi > 0 && !(47290..=47299).contains(&pi) && pi != 5037 {
                                ports.insert(pi);
                            }
                        }
                    }
                }
            }
        }
    }
    let vec: Vec<i32> = ports.into_iter().collect();
    match env.new_int_array(vec.len() as i32) {
        Ok(arr) => {
            let _ = env.set_int_array_region(&arr, 0, &vec);
            arr.into_raw()
        }
        Err(_) => std::ptr::null_mut(),
    }
}
