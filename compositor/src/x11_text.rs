//! XTEST text injection into Xwayland.
//!
//! X11 has no text-input protocol equivalent to Wayland's
//! `zwp_text_input_v3`; an Android IME commit therefore reaches an X11
//! client as synthesized key events. The injector mirrors `xdotool type`:
//! a spare keycode is temporarily mapped to the Unicode keysym of each
//! character (`0x01000000 + codepoint`), one press+release is faked via
//! the XTEST extension, and the original mapping is restored when the
//! injector is dropped. Control keys (Backspace/Delete/Return/Tab) use the
//! keycodes already present in the map.
//!
//! The connection is a second X client on Xwayland's socket (started with
//! `-ac`, so no auth). It is created lazily on the first commit and
//! dropped when Xwayland stops.

use std::collections::HashMap;
use std::os::unix::net::UnixStream;
use std::time::Duration;

use log::{info, warn};
use x11rb::connection::Connection;
use x11rb::protocol::xproto::{self, ConnectionExt as _, Keycode, Keysym, Window};
use x11rb::protocol::xtest;
use x11rb::rust_connection::{DefaultStream, RustConnection};
use x11rb::wrapper::ConnectionExt as _;

/// Unicode keysyms live at `0x01000000 + codepoint`.
const UNICODE_KEYSYM_BASE: Keysym = 0x0100_0000;

const KSYM_BACKSPACE: Keysym = 0xff08;
const KSYM_TAB: Keysym = 0xff09;
const KSYM_RETURN: Keysym = 0xff0d;
const KSYM_DELETE: Keysym = 0xffff;

/// Time between synthesized keys. The scratch keycode is remapped per
/// character; clients refresh their keymap asynchronously, so pressing the
/// next character immediately would let them decode it with the previous
/// (or already-updated) mapping. Same order of magnitude as xdotool's
/// default `--delay 12`.
const CHAR_DELAY: Duration = Duration::from_millis(12);

pub struct X11TextInjector {
    conn: RustConnection,
    root: Window,
    scratch: Keycode,
    levels: u8,
    saved: Vec<Keysym>,
    keycodes: HashMap<Keysym, Keycode>,
}

impl X11TextInjector {
    /// Connect to `<runtime_dir>/.X11-unix/X<display>` (Xwayland's socket).
    pub fn connect(runtime_dir: &str, display: u32) -> Result<Self, String> {
        let path = format!("{runtime_dir}/.X11-unix/X{display}");
        let stream = UnixStream::connect(&path).map_err(|e| format!("connect {path}: {e}"))?;
        let (stream, _peer) =
            DefaultStream::from_unix_stream(stream).map_err(|e| format!("stream: {e}"))?;
        let conn = RustConnection::connect_to_stream(stream, 0)
            .map_err(|e| format!("X connect: {e}"))?;
        let setup = conn.setup();
        let screen = setup
            .roots
            .first()
            .ok_or_else(|| "X server has no screen".to_string())?;
        let root = screen.root;

        let first = setup.min_keycode;
        let count = setup.max_keycode.saturating_sub(first) + 1;
        let map = conn
            .get_keyboard_mapping(first, count)
            .map_err(|e| format!("get_keyboard_mapping: {e}"))?
            .reply()
            .map_err(|e| format!("get_keyboard_mapping reply: {e}"))?;
        let levels = map.keysyms_per_keycode.max(1);

        // A keycode with no keysyms is free for the scratch mapping;
        // otherwise fall back to the last one and restore it later.
        let mut scratch = setup.max_keycode;
        'outer: for index in 0..count as usize {
            let start = index * levels as usize;
            let end = start + levels as usize;
            if map.keysyms.get(start..end).is_some_and(|slice| slice.iter().all(|k| *k == 0)) {
                scratch = first + index as Keycode;
                break 'outer;
            }
        }
        let saved = mapped_keysyms(&map.keysyms, scratch, first, levels)
            .ok_or_else(|| "scratch keycode outside the map".to_string())?;

        let mut keycodes = HashMap::new();
        for (index, code) in (first..=setup.max_keycode).enumerate() {
            let Some(slice) = map.keysyms.get(index * levels as usize..(index + 1) * levels as usize)
            else {
                break;
            };
            for keysym in slice.iter().copied().filter(|k| *k != 0) {
                keycodes.entry(keysym).or_insert(code);
            }
        }

        info!(
            "x11-text: connected to X{} (scratch keycode {})",
            display, scratch
        );
        Ok(Self {
            conn,
            root,
            scratch,
            levels,
            saved,
            keycodes,
        })
    }

    /// Type `text`: delete `delete_before` chars (Backspace) and
    /// `delete_after` chars (Delete), then the text itself.
    pub fn type_text(&mut self, text: &str, delete_before: u32, delete_after: u32) -> bool {
        for _ in 0..delete_before {
            if !self.press_keysym(KSYM_BACKSPACE) {
                return false;
            }
        }
        for _ in 0..delete_after {
            if !self.press_keysym(KSYM_DELETE) {
                return false;
            }
        }
        for ch in text.chars() {
            let ok = match ch {
                '\r' => true,
                '\n' => self.press_keysym(KSYM_RETURN),
                '\t' => self.press_keysym(KSYM_TAB),
                c if c.is_control() => true,
                c => self.type_char(c),
            };
            if !ok {
                return false;
            }
        }
        true
    }

    fn type_char(&mut self, ch: char) -> bool {
        let keysym = UNICODE_KEYSYM_BASE + ch as Keysym;
        let keysyms = vec![keysym; self.levels as usize];
        if let Err(e) =
            self.conn
                .change_keyboard_mapping(1, self.scratch, self.levels, &keysyms)
        {
            warn!("x11-text: remap failed: {e}");
            return false;
        }
        if self.conn.sync().is_err() {
            return false;
        }
        self.fake_key(self.scratch)
    }

    fn press_keysym(&mut self, keysym: Keysym) -> bool {
        match self.keycodes.get(&keysym).copied() {
            Some(code) => self.fake_key(code),
            None => {
                warn!("x11-text: no keycode for keysym {keysym:#x}");
                false
            }
        }
    }

    fn fake_key(&mut self, code: Keycode) -> bool {
        let press = xtest::fake_input(
            &self.conn,
            xproto::KEY_PRESS_EVENT,
            code,
            0,
            self.root,
            0,
            0,
            0,
        );
        let release = xtest::fake_input(
            &self.conn,
            xproto::KEY_RELEASE_EVENT,
            code,
            0,
            self.root,
            0,
            0,
            0,
        );
        if press.is_err() || release.is_err() {
            warn!("x11-text: XTEST fake_input failed");
            return false;
        }
        if self.conn.sync().is_err() {
            return false;
        }
        self.drain_events();
        std::thread::sleep(CHAR_DELAY);
        true
    }

    /// Discard asynchronous events (MappingNotify reaches every client).
    fn drain_events(&self) {
        while matches!(self.conn.poll_for_event(), Ok(Some(_))) {}
    }
}

impl Drop for X11TextInjector {
    fn drop(&mut self) {
        if self
            .conn
            .change_keyboard_mapping(1, self.scratch, self.levels, &self.saved)
            .is_ok()
        {
            let _ = self.conn.sync();
        }
    }
}

fn mapped_keysyms(
    all: &[Keysym],
    code: Keycode,
    first: Keycode,
    levels: u8,
) -> Option<Vec<Keysym>> {
    let index = code.checked_sub(first)? as usize;
    let start = index.checked_mul(levels as usize)?;
    all.get(start..start + levels as usize).map(|slice| slice.to_vec())
}