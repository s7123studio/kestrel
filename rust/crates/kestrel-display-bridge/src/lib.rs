use kestrel_proto::DisplayGeometry;
use serde::{Deserialize, Serialize};

pub const SHM_FRAME_MAGIC: u32 = 0x4B53_4642; // "KSFB"

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum PixelFormat {
    Rgba8888 = 1,
    Bgra8888 = 2,
    Rgbx8888 = 3,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub struct DamageRect {
    pub x: u32,
    pub y: u32,
    pub width: u32,
    pub height: u32,
}

/// Header placed at offset 0 of the shared-memory (`memfd`/`AHardwareBuffer`) display segment.
#[repr(C)]
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct ShmDisplayHeader {
    pub magic: u32,
    pub version: u32,
    pub width: u32,
    pub height: u32,
    pub stride_bytes: u32,
    pub format: u32,
    pub active_buffer_idx: u32,
    pub frame_seq: u64,
}

impl ShmDisplayHeader {
    pub fn new(width: u32, height: u32, format: PixelFormat) -> Self {
        Self {
            magic: SHM_FRAME_MAGIC,
            version: 1,
            width,
            height,
            stride_bytes: width * 4,
            format: format as u32,
            active_buffer_idx: 0,
            frame_seq: 0,
        }
    }

    pub fn required_shm_bytes(&self) -> usize {
        // Double-buffered RGBA framebuffer + 4KB aligned header page
        4096 + (self.stride_bytes as usize) * (self.height as usize) * 2
    }
}

/// Computes recommended KDE Plasma 6 Wayland fractional scale factor for phone & external displays.
pub fn compute_recommended_scale(width: u32, height: u32, dpi: u32, is_external: bool) -> f32 {
    if is_external {
        if width >= 3840 || height >= 2160 {
            1.5
        } else if width >= 2560 {
            1.25
        } else {
            1.0
        }
    } else if dpi >= 480 {
        2.0
    } else if dpi >= 360 {
        1.75
    } else {
        1.5
    }
}

pub fn build_display_geometry(
    display_id: u32,
    width: u32,
    height: u32,
    refresh_hz: u32,
    dpi: u32,
    is_external: bool,
) -> DisplayGeometry {
    DisplayGeometry {
        display_id,
        width,
        height,
        refresh_hz: refresh_hz.max(60),
        scale_factor: compute_recommended_scale(width, height, dpi, is_external),
        is_external,
    }
}

/// Maps Android KeyEvent keycodes to standard Linux evdev KEY_* codes for clean shortcut passthrough
/// (Esc, Alt+Tab, Ctrl+C, Super/Meta, F1-F12).
pub fn android_keycode_to_evdev(android_keycode: i32) -> Option<u16> {
    match android_keycode {
        111 => Some(1),   // KEYCODE_ESCAPE -> KEY_ESC
        61 => Some(15),   // KEYCODE_TAB -> KEY_TAB
        66 => Some(28),   // KEYCODE_ENTER -> KEY_ENTER
        67 => Some(14),   // KEYCODE_DEL -> KEY_BACKSPACE
        62 => Some(57),   // KEYCODE_SPACE -> KEY_SPACE
        113 => Some(29),  // KEYCODE_CTRL_LEFT -> KEY_LEFTCTRL
        114 => Some(97),  // KEYCODE_CTRL_RIGHT -> KEY_RIGHTCTRL
        57 => Some(56),   // KEYCODE_ALT_LEFT -> KEY_LEFTALT
        58 => Some(100),  // KEYCODE_ALT_RIGHT -> KEY_RIGHTALT
        59 => Some(42),   // KEYCODE_SHIFT_LEFT -> KEY_LEFTSHIFT
        60 => Some(54),   // KEYCODE_SHIFT_RIGHT -> KEY_RIGHTSHIFT
        117 => Some(125), // KEYCODE_META_LEFT -> KEY_LEFTMETA (Super)
        118 => Some(126), // KEYCODE_META_RIGHT -> KEY_RIGHTMETA
        19 => Some(103),  // KEYCODE_DPAD_UP -> KEY_UP
        20 => Some(108),  // KEYCODE_DPAD_DOWN -> KEY_DOWN
        21 => Some(105),  // KEYCODE_DPAD_LEFT -> KEY_LEFT
        22 => Some(106),  // KEYCODE_DPAD_RIGHT -> KEY_RIGHT
        // A-Z (Android 29..=54)
        29 => Some(30), // A
        30 => Some(48), // B
        31 => Some(46), // C
        32 => Some(32), // D
        33 => Some(18), // E
        34 => Some(33), // F
        35 => Some(34), // G
        36 => Some(35), // H
        37 => Some(23), // I
        38 => Some(36), // J
        39 => Some(37), // K
        40 => Some(38), // L
        41 => Some(50), // M
        42 => Some(49), // N
        43 => Some(24), // O
        44 => Some(25), // P
        45 => Some(16), // Q
        46 => Some(19), // R
        47 => Some(31), // S
        48 => Some(20), // T
        49 => Some(22), // U
        50 => Some(47), // V
        51 => Some(17), // W
        52 => Some(45), // X
        53 => Some(21), // Y
        54 => Some(44), // Z
        // F1-F12 (Android 131..=142)
        131 => Some(59),
        132 => Some(60),
        133 => Some(61),
        134 => Some(62),
        135 => Some(63),
        136 => Some(64),
        137 => Some(65),
        138 => Some(66),
        139 => Some(67),
        140 => Some(68),
        141 => Some(87),
        142 => Some(88),
        _ => None,
    }
}

/// Checks if the user pressed the safety pointer-release chord: Ctrl + Alt + Shift + Q.
pub fn is_release_capture_chord(ctrl: bool, alt: bool, shift: bool, android_keycode: i32) -> bool {
    ctrl && alt && shift && android_keycode == 45 // KEYCODE_Q
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn maps_desktop_shortcuts_and_scales_4k_external_display() {
        assert_eq!(android_keycode_to_evdev(111), Some(1)); // Esc
        assert_eq!(android_keycode_to_evdev(117), Some(125)); // Super
        assert_eq!(android_keycode_to_evdev(61), Some(15)); // Tab
        assert!(is_release_capture_chord(true, true, true, 45));
        assert!(!is_release_capture_chord(true, true, false, 45));

        let ext_4k = build_display_geometry(2, 3840, 2160, 120, 160, true);
        assert_eq!(ext_4k.scale_factor, 1.5);
        assert_eq!(ext_4k.refresh_hz, 120);

        let hdr = ShmDisplayHeader::new(1920, 1080, PixelFormat::Rgba8888);
        assert_eq!(hdr.required_shm_bytes(), 4096 + 1920 * 1080 * 4 * 2);
    }
}
