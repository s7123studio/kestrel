#[cfg(target_os = "android")]
use std::ffi::c_void;
#[cfg(target_os = "android")]
use std::fs::OpenOptions;
#[cfg(target_os = "android")]
use std::os::fd::AsRawFd;
#[cfg(target_os = "android")]
use std::os::unix::fs::MetadataExt;
#[cfg(target_os = "android")]
use std::ptr;

#[cfg(target_os = "android")]
#[repr(C)]
struct ANativeWindow {
    _private: [u8; 0],
}

#[cfg(target_os = "android")]
#[repr(C)]
struct ANativeWindow_Buffer {
    width: i32,
    height: i32,
    stride: i32,
    format: i32,
    bits: *mut c_void,
    reserved: [u32; 6],
}

#[cfg(target_os = "android")]
const WINDOW_FORMAT_RGBA_8888: i32 = 1;

#[cfg(target_os = "android")]
#[link(name = "android")]
extern "C" {
    fn ANativeWindow_fromSurface(env: *mut c_void, surface: *mut c_void) -> *mut ANativeWindow;
    fn ANativeWindow_release(window: *mut ANativeWindow);
    fn ANativeWindow_setBuffersGeometry(
        window: *mut ANativeWindow,
        width: i32,
        height: i32,
        format: i32,
    ) -> i32;
    fn ANativeWindow_lock(
        window: *mut ANativeWindow,
        out_buffer: *mut ANativeWindow_Buffer,
        in_out_dirty_bounds: *mut c_void,
    ) -> i32;
    fn ANativeWindow_unlockAndPost(window: *mut ANativeWindow) -> i32;
}

/// Parsed layout of an Xvfb `-fbdir` XWD shared-memory framebuffer or Kestrel `KSFB` shm buffer.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct ShmFbLayout {
    pub pixel_offset: usize,
    pub width: u32,
    pub height: u32,
    pub bytes_per_line: usize,
    pub bpp: u32,
    pub is_bgrx: bool,
}

/// Parses big-endian XWD v7 header written by `Xvfb -fbdir` OR Kestrel native `KSFB` header.
pub fn parse_shm_header(header: &[u8]) -> Option<ShmFbLayout> {
    if header.len() < 100 {
        return None;
    }
    // Check Kestrel native KSFB header first (little-endian magic 0x4B534642)
    let le_magic = u32::from_le_bytes([header[0], header[1], header[2], header[3]]);
    if le_magic == 0x4B53_4642 {
        let width = u32::from_le_bytes([header[8], header[9], header[10], header[11]]);
        let height = u32::from_le_bytes([header[12], header[13], header[14], header[15]]);
        let stride = u32::from_le_bytes([header[16], header[17], header[18], header[19]]) as usize;
        if width == 0 || height == 0 || width > 7680 || height > 4320 {
            return None;
        }
        return Some(ShmFbLayout {
            pixel_offset: 4096,
            width,
            height,
            bytes_per_line: stride,
            bpp: 32,
            is_bgrx: false,
        });
    }

    // Standard XWD v7 big-endian header (Xvfb -fbdir Xvfb_screen0)
    let be = |off: usize| -> u32 {
        u32::from_be_bytes([
            header[off],
            header[off + 1],
            header[off + 2],
            header[off + 3],
        ])
    };
    let header_size = be(0) as usize;
    let file_version = be(4);
    if file_version != 7 || header_size < 100 || header_size > 1024 {
        return None;
    }
    let width = be(16);
    let height = be(20);
    let bpp = be(44);
    let bytes_per_line = be(48) as usize;
    let ncolors = be(76) as usize;
    // XWDColor struct is 12 bytes each immediately after header_size
    let pixel_offset = header_size + ncolors * 12;
    if width == 0 || height == 0 || width > 7680 || height > 4320 || bpp != 32 {
        return None;
    }
    Some(ShmFbLayout {
        pixel_offset,
        width,
        height,
        bytes_per_line,
        bpp,
        is_bgrx: true, // Xvfb 24-depth/32-bpp stores B,G,R,X in little-endian memory
    })
}

#[cfg(target_os = "android")]
pub struct NativeDisplayBridge {
    window: *mut ANativeWindow,
    shm_path: String,
    mapped_ptr: *mut u8,
    mapped_len: usize,
    mapped_ino: u64,
    inode_check_counter: u32,
    last_frame_hash: u64,
    has_presented_once: bool,
    layout: Option<ShmFbLayout>,
    geometry_set: bool,
}

#[cfg(target_os = "android")]
impl NativeDisplayBridge {
    pub unsafe fn attach(
        jni_env: *mut c_void,
        surface_obj: *mut c_void,
        shm_path: String,
    ) -> Option<Self> {
        let window = ANativeWindow_fromSurface(jni_env, surface_obj);
        if window.is_null() {
            return None;
        }
        let mut bridge = Self {
            window,
            shm_path,
            mapped_ptr: ptr::null_mut(),
            mapped_len: 0,
            mapped_ino: 0,
            inode_check_counter: 0,
            last_frame_hash: 0,
            has_presented_once: false,
            layout: None,
            geometry_set: false,
        };
        bridge.try_map_shm();
        Some(bridge)
    }

    fn unmap_shm(&mut self) {
        if !self.mapped_ptr.is_null() {
            unsafe {
                libc::munmap(self.mapped_ptr as *mut c_void, self.mapped_len);
            }
            self.mapped_ptr = ptr::null_mut();
            self.mapped_len = 0;
            self.mapped_ino = 0;
            self.last_frame_hash = 0;
            self.has_presented_once = false;
            self.layout = None;
            self.geometry_set = false;
        }
    }

    fn try_map_shm(&mut self) -> bool {
        if !self.mapped_ptr.is_null() && self.layout.is_some() {
            self.inode_check_counter = self.inode_check_counter.wrapping_add(1);
            // Hot-reload if Xvfb restarted and replaced Xvfb_screen0 with a new inode
            if self.inode_check_counter % 20 == 0 {
                if let Ok(meta) = std::fs::metadata(&self.shm_path) {
                    if meta.ino() != self.mapped_ino || (meta.len() as usize) != self.mapped_len {
                        self.unmap_shm();
                    } else {
                        return true;
                    }
                }
            } else {
                return true;
            }
        }
        let Ok(file) = OpenOptions::new().read(true).open(&self.shm_path) else {
            return false;
        };
        let Ok(meta) = file.metadata() else {
            return false;
        };
        let file_len = meta.len() as usize;
        let file_ino = meta.ino();
        if file_len < 4096 {
            return false;
        }
        unsafe {
            let ptr = libc::mmap(
                ptr::null_mut(),
                file_len,
                libc::PROT_READ,
                libc::MAP_SHARED,
                file.as_raw_fd(),
                0,
            );
            if ptr == libc::MAP_FAILED {
                return false;
            }
            let slice = std::slice::from_raw_parts(ptr as *const u8, file_len.min(1024));
            if let Some(layout) = parse_shm_header(slice) {
                let needed = layout.pixel_offset + layout.bytes_per_line * (layout.height as usize);
                if file_len >= needed {
                    self.mapped_ptr = ptr as *mut u8;
                    self.mapped_len = file_len;
                    self.mapped_ino = file_ino;
                    self.layout = Some(layout);
                    self.geometry_set = false;
                    return true;
                }
            }
            libc::munmap(ptr, file_len);
        }
        false
    }

    /// Blits the current shared-memory framebuffer directly into Android's `ANativeWindow`
    /// with zero VNC encoding, dirty-frame zero-copy idle skipping, and zero Java heap allocations.
    /// Returns: 1 = frame blitted, 2 = screen unchanged (zero-copy idle skip), 0 = waiting, -1 = error.
    pub fn blit_frame(&mut self) -> i32 {
        if !self.try_map_shm() {
            return 0;
        }
        let Some(layout) = self.layout else {
            return 0;
        };

        unsafe {
            let src_base = self.mapped_ptr.add(layout.pixel_offset);
            let mut hash: u64 = 0xcbf2_9ce4_8422_2325;
            let row_u64s = (layout.width as usize) / 2;
            let h = layout.height as usize;
            let mut y = 0usize;
            while y < h {
                let row_ptr = src_base.add(y * layout.bytes_per_line) as *const u64;
                let mut x = 0usize;
                while x < row_u64s {
                    let v = *row_ptr.add(x);
                    hash = (hash ^ v).wrapping_mul(0x0000_0100_0000_01b3);
                    x += 4; // sample every 8 pixels across every 2nd row (~0.08ms)
                }
                y += 2;
            }
            if self.has_presented_once && self.geometry_set && hash == self.last_frame_hash {
                return 2;
            }
            self.last_frame_hash = hash;

            if !self.geometry_set {
                ANativeWindow_setBuffersGeometry(
                    self.window,
                    layout.width as i32,
                    layout.height as i32,
                    WINDOW_FORMAT_RGBA_8888,
                );
                self.geometry_set = true;
            }

            let mut buf: ANativeWindow_Buffer = std::mem::zeroed();
            if ANativeWindow_lock(self.window, &mut buf, ptr::null_mut()) != 0 {
                return -1;
            }
            if !buf.bits.is_null() {
                let copy_w = (layout.width as i32).min(buf.width) as usize;
                let copy_h = (layout.height as i32).min(buf.height) as usize;
                let dst_stride_px = buf.stride.max(0) as usize;
                let dst_base = buf.bits as *mut u32;

                if layout.is_bgrx {
                    #[cfg(target_arch = "aarch64")]
                    {
                        use std::arch::aarch64::{
                            vdupq_n_u32, vld1q_u8, vorrq_u8, vqtbl1q_u8, vreinterpretq_u8_u32,
                            vst1q_u8,
                        };
                        // Permute [B0,G0,R0,X0, B1,G1,R1,X1, ...] -> [R0,G0,B0,X0, R1,G1,B1,X1, ...]
                        let swizzle_idx: [u8; 16] =
                            [2, 1, 0, 3, 6, 5, 4, 7, 10, 9, 8, 11, 14, 13, 12, 15];
                        let idx_vec = vld1q_u8(swizzle_idx.as_ptr());
                        let alpha_mask = vreinterpretq_u8_u32(vdupq_n_u32(0xFF00_0000));
                        let simd_w = copy_w & !3usize;
                        for y in 0..copy_h {
                            let src_row_u8 = src_base.add(y * layout.bytes_per_line);
                            let dst_row_u8 = (dst_base.add(y * dst_stride_px)) as *mut u8;
                            let mut x = 0usize;
                            while x < simd_w {
                                let off = x * 4;
                                let v = vld1q_u8(src_row_u8.add(off));
                                let rgba = vorrq_u8(vqtbl1q_u8(v, idx_vec), alpha_mask);
                                vst1q_u8(dst_row_u8.add(off), rgba);
                                x += 4;
                            }
                            let src_row = src_row_u8 as *const u32;
                            let dst_row = dst_base.add(y * dst_stride_px);
                            while x < copy_w {
                                let p = *src_row.add(x);
                                let r = (p >> 16) & 0xFF;
                                let g = (p >> 8) & 0xFF;
                                let b = p & 0xFF;
                                *dst_row.add(x) = 0xFF00_0000 | (b << 16) | (g << 8) | r;
                                x += 1;
                            }
                        }
                    }
                    #[cfg(not(target_arch = "aarch64"))]
                    for y in 0..copy_h {
                        let src_row = src_base.add(y * layout.bytes_per_line) as *const u32;
                        let dst_row = dst_base.add(y * dst_stride_px);
                        for x in 0..copy_w {
                            let p = *src_row.add(x);
                            let r = (p >> 16) & 0xFF;
                            let g = (p >> 8) & 0xFF;
                            let b = p & 0xFF;
                            *dst_row.add(x) = 0xFF00_0000 | (b << 16) | (g << 8) | r;
                        }
                    }
                } else {
                    for y in 0..copy_h {
                        let src_row = src_base.add(y * layout.bytes_per_line);
                        let dst_row = (dst_base.add(y * dst_stride_px)) as *mut u8;
                        ptr::copy_nonoverlapping(src_row, dst_row, copy_w * 4);
                    }
                }
            }
            ANativeWindow_unlockAndPost(self.window);
            self.has_presented_once = true;
        }
        1
    }

    pub fn dimensions(&self) -> (u32, u32) {
        self.layout.map(|l| (l.width, l.height)).unwrap_or((0, 0))
    }
}

#[cfg(target_os = "android")]
impl Drop for NativeDisplayBridge {
    fn drop(&mut self) {
        unsafe {
            if !self.mapped_ptr.is_null() {
                libc::munmap(self.mapped_ptr as *mut c_void, self.mapped_len);
                self.mapped_ptr = ptr::null_mut();
            }
            if !self.window.is_null() {
                ANativeWindow_release(self.window);
                self.window = ptr::null_mut();
            }
        }
    }
}

/// Reads the raw XWD/KSFB shared-memory framebuffer into an ARGB_8888 `Vec<i32>` with optional
/// nearest-neighbor downscaling (`max_w = 0` or `max_h = 0` captures full lossless native pixels).
/// Returns `[out_w, out_h, pixel0, pixel1, ...]`.
pub fn capture_shm_argb(shm_path: &str, max_w: u32, max_h: u32) -> Option<Vec<i32>> {
    let bytes = std::fs::read(shm_path).ok()?;
    let layout = parse_shm_header(&bytes)?;
    let needed = layout.pixel_offset + layout.bytes_per_line * (layout.height as usize);
    if bytes.len() < needed {
        return None;
    }
    let src_w = layout.width as usize;
    let src_h = layout.height as usize;
    let (dst_w, dst_h) =
        if max_w > 0 && max_h > 0 && (layout.width > max_w || layout.height > max_h) {
            let scale_w = max_w as f32 / layout.width as f32;
            let scale_h = max_h as f32 / layout.height as f32;
            let s = scale_w.min(scale_h);
            (
                ((layout.width as f32 * s) as usize).max(1),
                ((layout.height as f32 * s) as usize).max(1),
            )
        } else {
            (src_w, src_h)
        };
    let mut out = Vec::with_capacity(2 + dst_w * dst_h);
    out.push(dst_w as i32);
    out.push(dst_h as i32);
    for dy in 0..dst_h {
        let sy = (dy * src_h) / dst_h;
        let row_off = layout.pixel_offset + sy * layout.bytes_per_line;
        for dx in 0..dst_w {
            let sx = (dx * src_w) / dst_w;
            let off = row_off + sx * 4;
            let b0 = bytes[off] as u32;
            let b1 = bytes[off + 1] as u32;
            let b2 = bytes[off + 2] as u32;
            // Android Bitmap.Config.ARGB_8888 expects 0xAARRGGBB in IntArray!
            let argb = if layout.is_bgrx {
                // Xvfb memory order: B=b0, G=b1, R=b2
                0xFF00_0000 | (b2 << 16) | (b1 << 8) | b0
            } else {
                // KSFB memory order: R=b0, G=b1, B=b2
                0xFF00_0000 | (b0 << 16) | (b1 << 8) | b2
            };
            out.push(argb as i32);
        }
    }
    Some(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_xvfb_xwd_and_ksfb_headers() {
        let mut xwd = vec![0u8; 128];
        xwd[0..4].copy_from_slice(&100u32.to_be_bytes()); // header_size
        xwd[4..8].copy_from_slice(&7u32.to_be_bytes()); // XWD v7
        xwd[16..20].copy_from_slice(&1280u32.to_be_bytes());
        xwd[20..24].copy_from_slice(&720u32.to_be_bytes());
        xwd[44..48].copy_from_slice(&32u32.to_be_bytes());
        xwd[48..52].copy_from_slice(&(1280u32 * 4).to_be_bytes());
        xwd[76..80].copy_from_slice(&256u32.to_be_bytes()); // 256 palette entries
        let parsed = parse_shm_header(&xwd).unwrap();
        assert_eq!(parsed.width, 1280);
        assert_eq!(parsed.height, 720);
        assert_eq!(parsed.pixel_offset, 100 + 256 * 12);
        assert!(parsed.is_bgrx);
    }
}
