mod anim;
mod media;
mod ops;
mod opus;
mod repair;
mod shell;
mod trim;
mod webp;

use serde_json::json;
use std::ffi::{CStr, CString};
use std::os::raw::c_char;

fn to_str(p: *const c_char) -> String {
    if p.is_null() { return String::new(); }
    unsafe { CStr::from_ptr(p) }.to_string_lossy().into_owned()
}

fn out(v: serde_json::Value) -> *mut c_char {
    CString::new(v.to_string())
        .unwrap_or_else(|_| CString::new("{\"ok\":false,\"error\":\"encoding\"}").unwrap())
        .into_raw()
}

#[no_mangle]
pub extern "C" fn wa_free_string(p: *mut c_char) {
    if !p.is_null() { unsafe { drop(CString::from_raw(p)); } }
}

#[no_mangle]
pub extern "C" fn wa_root_status() -> *mut c_char {
    out(match shell::root_ok() {
        Ok(()) => json!({"ok": true}),
        Err(e) => json!({"ok": false, "error": e}),
    })
}

#[no_mangle]
pub extern "C" fn wa_env_check(req: *const c_char) -> *mut c_char { out(ops::env(&to_str(req))) }

#[no_mangle]
pub extern "C" fn wa_inject_pack(req: *const c_char) -> *mut c_char { out(ops::inject_pack(&to_str(req))) }

#[no_mangle]
pub extern "C" fn wa_inject_favorite(req: *const c_char) -> *mut c_char { out(ops::inject_favorite(&to_str(req))) }

#[no_mangle]
pub extern "C" fn wa_remove_pack(req: *const c_char) -> *mut c_char { out(ops::remove_pack(&to_str(req))) }

/// Animated WebP re-encode with baked overlay (no root needed).
#[no_mangle]
pub extern "C" fn wa_overlay_animated(req: *const c_char) -> *mut c_char { out(anim::overlay_animated(&to_str(req))) }

/// Any common image format (or raw RGBA) -> 512x512 static/animated WebP.
#[no_mangle]
pub extern "C" fn wa_encode_image(req: *const c_char) -> *mut c_char { out(media::encode_image(&to_str(req))) }

/// Raw RGBA video frames -> animated WebP (10 fps, <= 10 s, <= 500 KB).
#[no_mangle]
pub extern "C" fn wa_encode_anim(req: *const c_char) -> *mut c_char { out(media::encode_anim(&to_str(req))) }

/// Raw s16le mono PCM -> Ogg Opus.
#[no_mangle]
pub extern "C" fn wa_encode_opus(req: *const c_char) -> *mut c_char { out(media::encode_opus(&to_str(req))) }

/// Ogg Opus interval trim (no re-encode), always from the original file.
#[no_mangle]
pub extern "C" fn wa_trim_opus(req: *const c_char) -> *mut c_char { out(trim::trim(&to_str(req))) }

/// List stickers.db backups available in WhatsApp's private storage.
#[no_mangle]
pub extern "C" fn wa_list_backups(req: *const c_char) -> *mut c_char { out(repair::list_backups(&to_str(req))) }

/// Restore a stickers.db backup (force-stop, copy, clean WAL, chown/chmod).
#[no_mangle]
pub extern "C" fn wa_restore_backup(req: *const c_char) -> *mut c_char { out(repair::restore_backup(&to_str(req))) }