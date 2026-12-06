//! Client side of the X11 physical-keyboard IME bridge.
//!
//! The rootfs helper `tawc-ime-bridge` owns an fcitx5 D-Bus input
//! context. TAWC forwards hardware keys to it while an X11 window has the
//! keyboard focus, and the helper answers whether fcitx consumed the key.
//! Commits come back as UTF-8 text and are typed into the focused X11
//! window with [`crate::x11_text`]; candidates/preedit are drawn by
//! fcitx's own X11 UI.
//!
//! Frames (little endian): `type: u8, len: u32, payload[len]`.
//! `K` keycode/keysym/state/time/release, `H` handled, `C` commit text,
//! `F` forward-to-application.

use std::io::{Read, Write};
use std::os::fd::{FromRawFd, OwnedFd};
use std::os::unix::net::UnixStream;
use std::time::Duration;

/// Abstract socket name the rootfs helper listens on.
pub const SOCKET_NAME: &[u8] = b"tawc-ime";

static SEQUENCE: std::sync::atomic::AtomicU32 = std::sync::atomic::AtomicU32::new(0);

/// How long to wait for fcitx's handled reply before falling back to the
/// normal X11 key path.
const REPLY_TIMEOUT: Duration = Duration::from_millis(800);

pub struct KeyResult {
    pub handled: bool,
    /// Text fcitx committed while processing this key.
    pub commits: Vec<String>,
    /// fcitx wants this key delivered to the application.
    pub forward: bool,
}

pub struct X11Ime {
    stream: UnixStream,
    /// Set when the socket failed (not a timeout): the helper exited or
    /// the connection was reset. The next key reconnects.
    dead: bool,
}

/// Connect to a Linux abstract-namespace Unix socket. Android's std does
/// not expose `SocketAddrExt`, so build the sockaddr by hand.
fn connect_abstract(name: &[u8]) -> Option<UnixStream> {
    // SAFETY: plain libc socket setup; the fd is owned immediately.
    unsafe {
        let fd = libc::socket(libc::AF_UNIX, libc::SOCK_STREAM | libc::SOCK_CLOEXEC, 0);
        if fd < 0 {
            return None;
        }
        let mut addr: libc::sockaddr_un = std::mem::zeroed();
        addr.sun_family = libc::AF_UNIX as libc::sa_family_t;
        if name.len() + 1 > addr.sun_path.len() {
            libc::close(fd);
            return None;
        }
        for (index, byte) in name.iter().enumerate() {
            addr.sun_path[index + 1] = *byte as libc::c_char;
        }
        let len = (std::mem::size_of::<libc::sa_family_t>() + 1 + name.len()) as libc::socklen_t;
        if libc::connect(
            fd,
            &addr as *const libc::sockaddr_un as *const libc::sockaddr,
            len,
        ) < 0
        {
            libc::close(fd);
            return None;
        }
        Some(UnixStream::from(OwnedFd::from_raw_fd(fd)))
    }
}

impl X11Ime {
    pub fn connect() -> Option<Self> {
        let stream = connect_abstract(SOCKET_NAME)?;
        stream.set_read_timeout(Some(REPLY_TIMEOUT)).ok()?;
        Some(Self { stream, dead: false })
    }

    pub fn is_dead(&self) -> bool {
        self.dead
    }

    /// Mirror keyboard-focus state to the helper so fcitx resets its
    /// composition and hides the candidate window when the text target
    /// goes away.
    pub fn set_focus(&mut self, focused: bool) {
        let _ = self.write_frame(b'G', &[focused as u8]);
    }

    /// Tell fcitx where the caret is (X root pixels) so it can place the
    /// candidate window.
    pub fn cursor_rect(&mut self, x: i32, y: i32, w: i32, h: i32) {
        let mut payload = [0u8; 16];
        payload[0..4].copy_from_slice(&x.to_le_bytes());
        payload[4..8].copy_from_slice(&y.to_le_bytes());
        payload[8..12].copy_from_slice(&w.to_le_bytes());
        payload[12..16].copy_from_slice(&h.to_le_bytes());
        let _ = self.write_frame(b'R', &payload);
    }

    /// Send one key event and wait for fcitx's verdict. `None` when the
    /// helper died or did not answer in time.
    pub fn key(
        &mut self,
        keycode: u32,
        keysym: u32,
        state: u32,
        time: u32,
        release: bool,
    ) -> Option<KeyResult> {
        let seq = SEQUENCE.fetch_add(1, std::sync::atomic::Ordering::Relaxed).wrapping_add(1);
        let mut payload = [0u8; 21];
        payload[0..4].copy_from_slice(&keycode.to_le_bytes());
        payload[4..8].copy_from_slice(&keysym.to_le_bytes());
        payload[8..12].copy_from_slice(&state.to_le_bytes());
        payload[12..16].copy_from_slice(&time.to_le_bytes());
        payload[16] = release as u8;
        payload[17..21].copy_from_slice(&seq.to_le_bytes());
        self.write_frame(b'K', &payload)?;

        let mut result = KeyResult {
            handled: false,
            commits: Vec::new(),
            forward: false,
        };
        loop {
            let (ty, data) = self.read_frame()?;
            match ty {
                b'H' => {
                    let handled = data.first().is_some_and(|h| *h != 0);
                    if data.len() >= 5 {
                        let reply_seq = u32::from_le_bytes([
                            data[1], data[2], data[3], data[4],
                        ]);
                        if reply_seq != seq {
                            // Stale reply for an earlier timed-out key.
                            continue;
                        }
                    }
                    result.handled = handled;
                    return Some(result);
                }
                b'C' => {
                    if let Ok(text) = String::from_utf8(data) {
                        if !text.is_empty() {
                            result.commits.push(text);
                        }
                    }
                }
                b'F' => result.forward = true,
                _ => {}
            }
        }
    }

    fn write_frame(&mut self, ty: u8, payload: &[u8]) -> Option<()> {
        let mut head = [0u8; 5];
        head[0] = ty;
        head[1..5].copy_from_slice(&(payload.len() as u32).to_le_bytes());
        if self.stream.write_all(&head).is_err() || self.stream.write_all(payload).is_err() {
            self.dead = true;
            return None;
        }
        Some(())
    }

    fn read_frame(&mut self) -> Option<(u8, Vec<u8>)> {
        let mut head = [0u8; 5];
        match self.stream.read_exact(&mut head) {
            Ok(()) => {}
            Err(e)
                if matches!(
                    e.kind(),
                    std::io::ErrorKind::WouldBlock | std::io::ErrorKind::TimedOut
                ) =>
            {
                return None;
            }
            Err(_) => {
                self.dead = true;
                return None;
            }
        }
        let len = u32::from_le_bytes([head[1], head[2], head[3], head[4]]) as usize;
        if len > 64 * 1024 {
            self.dead = true;
            return None;
        }
        let mut payload = vec![0u8; len];
        if self.stream.read_exact(&mut payload).is_err() {
            self.dead = true;
            return None;
        }
        Some((head[0], payload))
    }
}