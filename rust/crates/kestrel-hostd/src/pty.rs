#[cfg(unix)]
use std::collections::HashMap;
#[cfg(unix)]
use std::ffi::CString;
#[cfg(unix)]
use std::os::fd::RawFd;
#[cfg(unix)]
use std::sync::atomic::{AtomicI32, Ordering};
#[cfg(unix)]
use std::sync::{Mutex, OnceLock};

#[cfg(unix)]
struct PtySession {
    master_fd: RawFd,
    child_pid: libc::pid_t,
}

#[cfg(unix)]
static NEXT_PTY_ID: AtomicI32 = AtomicI32::new(1);

#[cfg(unix)]
fn sessions() -> &'static Mutex<HashMap<i32, PtySession>> {
    static MAP: OnceLock<Mutex<HashMap<i32, PtySession>>> = OnceLock::new();
    MAP.get_or_init(|| Mutex::new(HashMap::new()))
}

/// Spawns a real Unix PTY (`openpty` + `fork` + `setsid` + `TIOCSCTTY` + `execve`)
/// so full-screen interactive Linux TUI apps (`vim`, `neovim`, `htop`, `tmux`) work natively on Android.
#[cfg(unix)]
pub fn spawn_pty(
    executable: &str,
    args: &[String],
    env_vars: &[String],
    cwd: &str,
    cols: u16,
    rows: u16,
) -> Result<i32, String> {
    let master_fd: RawFd;
    let slave_fd: RawFd;
    let mut winsize = libc::winsize {
        ws_row: rows.max(1),
        ws_col: cols.max(1),
        ws_xpixel: 0,
        ws_ypixel: 0,
    };

    // Open /dev/ptmx directly (works identically on Android Bionic and standard Linux without libutil)
    unsafe {
        master_fd = libc::open(c"/dev/ptmx".as_ptr(), libc::O_RDWR | libc::O_NOCTTY);
        if master_fd < 0 {
            return Err(format!(
                "open(/dev/ptmx) failed: {}",
                std::io::Error::last_os_error()
            ));
        }
        if libc::grantpt(master_fd) != 0 || libc::unlockpt(master_fd) != 0 {
            let err = std::io::Error::last_os_error();
            libc::close(master_fd);
            return Err(format!("grantpt/unlockpt failed: {err}"));
        }
        let mut pts_buf = [0 as libc::c_char; 128];
        if libc::ptsname_r(master_fd, pts_buf.as_mut_ptr(), pts_buf.len()) != 0 {
            let err = std::io::Error::last_os_error();
            libc::close(master_fd);
            return Err(format!("ptsname_r failed: {err}"));
        }
        slave_fd = libc::open(pts_buf.as_ptr(), libc::O_RDWR | libc::O_NOCTTY);
        if slave_fd < 0 {
            let err = std::io::Error::last_os_error();
            libc::close(master_fd);
            return Err(format!("open(slave_pts) failed: {err}"));
        }
        let _ = libc::ioctl(master_fd, libc::TIOCSWINSZ as _, &mut winsize);
    }

    let c_exe = CString::new(executable).map_err(|e| e.to_string())?;
    let c_cwd = CString::new(cwd).map_err(|e| e.to_string())?;
    let mut c_args: Vec<CString> = Vec::with_capacity(args.len() + 1);
    c_args.push(c_exe.clone());
    for a in args {
        c_args.push(CString::new(a.as_str()).map_err(|e| e.to_string())?);
    }
    let mut arg_ptrs: Vec<*const libc::c_char> = c_args.iter().map(|s| s.as_ptr()).collect();
    arg_ptrs.push(std::ptr::null());

    let mut c_envs: Vec<CString> = Vec::with_capacity(env_vars.len());
    for e in env_vars {
        c_envs.push(CString::new(e.as_str()).map_err(|e| e.to_string())?);
    }
    let mut env_ptrs: Vec<*const libc::c_char> = c_envs.iter().map(|s| s.as_ptr()).collect();
    env_ptrs.push(std::ptr::null());

    let pid = unsafe { libc::fork() };
    if pid < 0 {
        unsafe {
            libc::close(master_fd);
            libc::close(slave_fd);
        }
        return Err(format!("fork failed: {}", std::io::Error::last_os_error()));
    }

    if pid == 0 {
        // Child process
        unsafe {
            libc::close(master_fd);
            libc::setsid();
            libc::ioctl(slave_fd, libc::TIOCSCTTY as _, 0);
            libc::dup2(slave_fd, 0);
            libc::dup2(slave_fd, 1);
            libc::dup2(slave_fd, 2);
            if slave_fd > 2 {
                libc::close(slave_fd);
            }
            let _ = libc::chdir(c_cwd.as_ptr());
            libc::execve(c_exe.as_ptr(), arg_ptrs.as_ptr(), env_ptrs.as_ptr());
            libc::_exit(127);
        }
    }

    // Parent process
    unsafe {
        libc::close(slave_fd);
        // Keep master_fd blocking for clean read loop on dedicated IO thread
    }

    let id = NEXT_PTY_ID.fetch_add(1, Ordering::Relaxed);
    sessions().lock().unwrap().insert(
        id,
        PtySession {
            master_fd,
            child_pid: pid,
        },
    );
    Ok(id)
}

#[cfg(unix)]
pub fn read_pty(session_id: i32, max_bytes: usize) -> Option<Vec<u8>> {
    let fd = sessions().lock().ok()?.get(&session_id)?.master_fd;
    let mut buf = vec![0u8; max_bytes.clamp(64, 65536)];
    let n = unsafe { libc::read(fd, buf.as_mut_ptr() as *mut libc::c_void, buf.len()) };
    if n <= 0 {
        return None;
    }
    buf.truncate(n as usize);
    Some(buf)
}

#[cfg(unix)]
pub fn write_pty(session_id: i32, data: &[u8]) -> bool {
    let fd = match sessions()
        .lock()
        .ok()
        .and_then(|m| m.get(&session_id).map(|s| s.master_fd))
    {
        Some(f) => f,
        None => return false,
    };
    let mut written = 0usize;
    let mut retries = 0usize;
    while written < data.len() {
        let n = unsafe {
            libc::write(
                fd,
                data[written..].as_ptr() as *const libc::c_void,
                data.len() - written,
            )
        };
        if n > 0 {
            written += n as usize;
            retries = 0;
            continue;
        }
        if n < 0 {
            let err = std::io::Error::last_os_error().raw_os_error().unwrap_or(0);
            if err == libc::EINTR {
                continue;
            }
            if (err == libc::EAGAIN || err == libc::EWOULDBLOCK) && retries < 250 {
                retries += 1;
                std::thread::sleep(std::time::Duration::from_millis(2));
                continue;
            }
        }
        return false;
    }
    true
}

#[cfg(unix)]
pub fn resize_pty(session_id: i32, cols: u16, rows: u16) -> bool {
    let fd = match sessions()
        .lock()
        .ok()
        .and_then(|m| m.get(&session_id).map(|s| s.master_fd))
    {
        Some(f) => f,
        None => return false,
    };
    let mut ws = libc::winsize {
        ws_row: rows.max(1),
        ws_col: cols.max(1),
        ws_xpixel: 0,
        ws_ypixel: 0,
    };
    unsafe { libc::ioctl(fd, libc::TIOCSWINSZ as _, &mut ws) == 0 }
}

#[cfg(unix)]
pub fn close_pty(session_id: i32) {
    if let Some(sess) = sessions()
        .lock()
        .ok()
        .and_then(|mut m| m.remove(&session_id))
    {
        unsafe {
            libc::kill(sess.child_pid, libc::SIGHUP);
            libc::kill(sess.child_pid, libc::SIGKILL);
            libc::close(sess.master_fd);
            let mut status = 0;
            libc::waitpid(sess.child_pid, &mut status, libc::WNOHANG);
        }
    }
}
