use std::ffi::{CStr, CString};
use std::sync::Arc;

use kestrel_guestd::GuestDaemon;
use kestrel_hostd::ffi::{
    kestrel_core_version, kestrel_display_recommended_scale, kestrel_evaluate_doctor_json,
    kestrel_free_cstr, kestrel_map_keycode, kestrel_term_create, kestrel_term_destroy,
    kestrel_term_feed, kestrel_term_snapshot_json,
};
use kestrel_hostd::HostDaemon;
use kestrel_proto::OperatingMode;
use kestrel_runtime::{DoctorReport, HardwareProbeInput, ReadinessGrade};
use kestrel_term_core::TerminalSnapshot;
use tokio::net::{TcpListener, TcpStream};

#[tokio::test]
async fn full_hostd_to_guestd_tcp_roundtrip() {
    let tmp = std::env::temp_dir().join("kestrel_e2e_host_guest");
    let _ = std::fs::remove_dir_all(&tmp);
    std::fs::create_dir_all(&tmp).unwrap();

    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();

    let guest = Arc::new(GuestDaemon::new(tmp.clone()));
    let g_clone = guest.clone();
    let srv = tokio::spawn(async move {
        if let Ok((stream, _)) = listener.accept().await {
            let _ = g_clone.serve_connection(stream).await;
        }
    });

    let host = HostDaemon::new();
    let mut client = TcpStream::connect(addr).await.unwrap();

    // 1. Ping guestd
    let pong = host.ping_guest(&mut client, "kestrel-e2e").await.unwrap();
    assert_eq!(pong.nonce, "kestrel-e2e");

    // 2. Fetch Desktop metrics
    let m_desktop = host.fetch_guest_metrics(&mut client).await.unwrap();
    assert_eq!(m_desktop.mode, OperatingMode::Desktop as i32);
    assert!(m_desktop.gpu_utilization_pct > 0.0);

    // 3. Switch to Pocket Server (Headless) mode -> Plasma 6 stops, RAM drops
    let msg = host
        .switch_guest_mode(&mut client, OperatingMode::Headless)
        .await
        .unwrap();
    assert!(msg.contains("Headless"));

    let m_headless = host.fetch_guest_metrics(&mut client).await.unwrap();
    assert_eq!(m_headless.mode, OperatingMode::Headless as i32);
    assert_eq!(m_headless.gpu_utilization_pct, 0.0);
    assert!(m_desktop.mem_total_bytes > 0);
    assert!(m_headless.mem_total_bytes > 0);

    drop(client);
    let _ = srv.await;
    let _ = std::fs::remove_dir_all(&tmp);
}

#[test]
fn ffi_bridge_doctor_terminal_and_display_work_cleanly() {
    unsafe {
        let ver_ptr = kestrel_core_version();
        let ver = CStr::from_ptr(ver_ptr).to_str().unwrap().to_string();
        kestrel_free_cstr(ver_ptr);
        assert!(ver.starts_with("1.0.0"));

        // Doctor JSON FFI
        let probe = HardwareProbeInput {
            device_model: "Pixel 10 Pro".into(),
            android_sdk: 36,
            abi: "arm64-v8a".into(),
            kernel_release: "6.12.20-android16".into(),
            page_size_bytes: 16384,
            total_ram_mb: 16384,
            free_storage_mb: 64000,
            has_adb_wireless: true,
            has_shizuku: false,
            has_root: false,
            avf_supported_hw: true,
            avf_custom_vm_permitted: true,
            virtio_gpu_available: true,
            gpu_renderer: "Immortalis".into(),
            vulkan_version: "1.4".into(),
            phantom_process_killer_disabled: true,
            battery_optimization_ignored: true,
        };
        let c_probe = CString::new(serde_json::to_string(&probe).unwrap()).unwrap();
        let report_ptr = kestrel_evaluate_doctor_json(c_probe.as_ptr());
        let report_str = CStr::from_ptr(report_ptr).to_str().unwrap().to_string();
        kestrel_free_cstr(report_ptr);
        let report: DoctorReport = serde_json::from_str(&report_str).unwrap();
        assert_eq!(report.grade, ReadinessGrade::S);

        // Native Terminal FFI
        let term = kestrel_term_create(80, 24);
        let bytes = b"kestrel@debian:~$ echo 120Hz\r\n120Hz\r\n";
        kestrel_term_feed(term, bytes.as_ptr(), bytes.len());
        let snap_ptr = kestrel_term_snapshot_json(term);
        let snap_str = CStr::from_ptr(snap_ptr).to_str().unwrap().to_string();
        kestrel_free_cstr(snap_ptr);
        kestrel_term_destroy(term);
        let snap: TerminalSnapshot = serde_json::from_str(&snap_str).unwrap();
        assert_eq!(snap.lines[0], "kestrel@debian:~$ echo 120Hz");
        assert_eq!(snap.lines[1], "120Hz");

        // Display & Keycode FFI
        assert_eq!(kestrel_map_keycode(111), 1); // Esc -> KEY_ESC
        assert_eq!(
            kestrel_display_recommended_scale(3840, 2160, 160, true),
            1.5
        );
    }
}
