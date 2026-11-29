//! WhatsApp stickers.db repair: list backups and restore one.
//!
//! Restore order (all as root), exactly as documented in ops.rs:
//!   1. am force-stop <package>
//!   2. snapshot the CURRENT db as stickers.db.bak-<now> (restore is undoable)
//!   3. copy the chosen backup over stickers.db
//!   4. rm -f stickers.db-wal stickers.db-shm
//!   5. chown wa_uid:wa_gid, chmod 660, restorecon
//!   6. prune older backups (only the newest survives, same policy as ops.rs)

use serde::Deserialize;
use serde_json::{json, Value};
use std::time::{SystemTime, UNIX_EPOCH};

use crate::shell::{q, root_ok, su};

#[derive(Deserialize)]
struct Req {
    package: String,
    #[serde(default)]
    backup: Option<String>,
    #[serde(default)]
    relaunch: bool,
}

fn e<E: std::fmt::Display>(x: E) -> String { x.to_string() }

fn valid_pkg(p: &str) -> bool {
    !p.is_empty() && p.chars().all(|c| c.is_ascii_alphanumeric() || c == '.' || c == '_')
}

fn now_ms() -> u64 {
    SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_millis() as u64).unwrap_or(0)
}

fn parse(req: &str) -> Result<Req, String> {
    let r: Req = serde_json::from_str(req).map_err(e)?;
    if !valid_pkg(&r.package) { return Err("bad package".into()); }
    Ok(r)
}

fn db_dir(pkg: &str) -> String { format!("/data/data/{pkg}/databases") }
fn db_path(pkg: &str) -> String { format!("{}/stickers.db", db_dir(pkg)) }

fn wa_owner(pkg: &str) -> Result<(u32, u32), String> {
    let out = su(&format!("stat -c %u:%g {}", q(&db_dir(pkg))), 15)?;
    let (a, b) = out.split_once(':').ok_or_else(|| format!("bad stat output: {out}"))?;
    Ok((a.trim().parse().map_err(e)?, b.trim().parse().map_err(e)?))
}

struct Backup { name: String, size: u64, mtime_ms: u64 }

fn read_backups(db: &str) -> Result<Vec<Backup>, String> {
    let cmd = format!(
        "for f in {}.bak-*; do [ -f \"$f\" ] || continue; stat -c '%n|%s|%Y' \"$f\"; done",
        q(db));
    let out = su(&cmd, 20)?;
    let mut v: Vec<Backup> = Vec::new();
    for line in out.lines() {
        let mut it = line.trim().split('|');
        let path = it.next().unwrap_or("").trim();
        let size = it.next().unwrap_or("0").trim().parse::<u64>().unwrap_or(0);
        let secs = it.next().unwrap_or("0").trim().parse::<u64>().unwrap_or(0);
        if path.is_empty() { continue; }
        let name = path.rsplit('/').next().unwrap_or(path).to_string();
        if !name.starts_with("stickers.db.bak-") { continue; }
        v.push(Backup { name, size, mtime_ms: secs * 1000 });
    }
    v.sort_by(|a, b| b.mtime_ms.cmp(&a.mtime_ms).then(a.name.cmp(&b.name)));
    Ok(v)
}

fn db_info(db: &str) -> Value {
    let out = su(&format!("stat -c '%s|%Y' {} 2>/dev/null", q(db)), 15).unwrap_or_default();
    let mut it = out.trim().split('|');
    let size = it.next().unwrap_or("").trim().parse::<u64>().unwrap_or(0);
    let secs = it.next().unwrap_or("").trim().parse::<u64>().unwrap_or(0);
    if size == 0 && secs == 0 {
        json!({ "exists": false })
    } else {
        json!({ "exists": true, "size": size, "mtime_ms": secs * 1000 })
    }
}

/// Same rotation safety net used by ops.rs (force-stop/relaunch may flip it).
struct RotationGuard { accel: Option<String>, user: Option<String> }

fn clean_setting(v: &str) -> Option<String> {
    let v = v.trim();
    if !v.is_empty() && v.len() <= 3 && v.chars().all(|c| c.is_ascii_digit()) {
        Some(v.to_string())
    } else { None }
}

impl RotationGuard {
    fn capture() -> Self {
        let out = su(
            "settings get system accelerometer_rotation; settings get system user_rotation", 10,
        ).unwrap_or_default();
        let mut it = out.lines();
        RotationGuard {
            accel: it.next().and_then(clean_setting),
            user: it.next().and_then(clean_setting),
        }
    }
}

impl Drop for RotationGuard {
    fn drop(&mut self) {
        let mut script = String::new();
        if let Some(v) = &self.accel {
            script += &format!(
                "[ \"$(settings get system accelerometer_rotation)\" = \"{v}\" ] || settings put system accelerometer_rotation {v}\n");
        }
        if let Some(v) = &self.user {
            script += &format!(
                "[ \"$(settings get system user_rotation)\" = \"{v}\" ] || settings put system user_rotation {v}\n");
        }
        if !script.is_empty() { let _ = su(&script, 10); }
    }
}

fn relaunch(pkg: &str) {
    // Never use `monkey` here: it leaves auto-rotate enabled.
    let direct = format!(
        "am start -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -p {pkg} 2>&1");
    if let Ok(out) = su(&direct, 20) {
        if !out.contains("Error") { return; }
    }
    let resolve = format!(
        "cmd package resolve-activity --brief -c android.intent.category.LAUNCHER {pkg} 2>/dev/null");
    if let Ok(out) = su(&resolve, 20) {
        if let Some(comp) = out.lines().rev().map(str::trim)
            .find(|l| l.contains('/') && !l.contains(' '))
        {
            let _ = su(&format!("am start -n {} >/dev/null 2>&1", q(comp)), 20);
        }
    }
}

// ------------------------------------------------------------------ list
pub fn list_backups(req: &str) -> Value {
    match list_inner(req) {
        Ok(v) => v,
        Err(err) => json!({ "ok": false, "error": err }),
    }
}

fn list_inner(req: &str) -> Result<Value, String> {
    let r = parse(req)?;
    root_ok()?;
    let db = db_path(&r.package);
    let backups = read_backups(&db)?;
    Ok(json!({
        "ok": true,
        "db": db_info(&db),
        "backups": backups.iter()
            .map(|b| json!({ "name": b.name, "size": b.size, "mtime_ms": b.mtime_ms }))
            .collect::<Vec<_>>()
    }))
}

// --------------------------------------------------------------- restore
pub fn restore_backup(req: &str) -> Value {
    match restore_inner(req) {
        Ok(v) => v,
        Err(err) => json!({ "ok": false, "error": err }),
    }
}

fn restore_inner(req: &str) -> Result<Value, String> {
    let r = parse(req)?;
    root_ok()?;
    let _rot = RotationGuard::capture();

    let db = db_path(&r.package);
    let backups = read_backups(&db)?;
    if backups.is_empty() { return Err("no stickers.db backup found".into()); }

    let chosen = match &r.backup {
        Some(n) => {
            if !n.starts_with("stickers.db.bak-") || n.contains('/') || n.contains('\'') {
                return Err("bad backup name".into());
            }
            backups.iter().find(|b| &b.name == n).ok_or("backup not found")?
        }
        None => &backups[0],
    };
    let src = format!("{}/{}", db_dir(&r.package), chosen.name);

    // Validate the SQLite magic BEFORE touching anything.
    let head = su(&format!("head -c 15 {}", q(&src)), 15)?;
    if head.trim() != "SQLite format 3" {
        return Err("backup is not a valid SQLite database".into());
    }

    let (uid, gid) = wa_owner(&r.package)?;

    // 1) stop WhatsApp so nothing rewrites the database mid-restore
    su(&format!("am force-stop {}", r.package), 20)?;

    // 2) safety snapshot of the current state
    let have_live = su(&format!("test -f {}", q(&db)), 10).is_ok();
    let snap_ms = now_ms();
    let snapshot = format!("{db}.bak-{snap_ms}");
    if have_live {
        su(&format!("cp {} {}", q(&db), q(&snapshot)), 30)?;
    }

    // 3..5) restore + drop stale WAL/SHM + fix ownership/permissions/context
    let cmd = format!(
        "cp {src} {db} && rm -f {db}-wal {db}-shm && chown {uid}:{gid} {db} && \
         chmod 660 {db} && (restorecon {db} 2>/dev/null; true)",
        src = q(&src), db = q(&db), uid = uid, gid = gid);
    su(&cmd, 30)?;

    // 6) keep only the newest backup (the safety copy when we made one)
    let keep = if have_live { snapshot.clone() } else { src.clone() };
    let _ = su(&format!(
        "for f in {}.bak-*; do case \"$f\" in {}*) ;; *) rm -f \"$f\" ;; esac; done",
        q(&db), q(&keep)), 15);

    if r.relaunch { relaunch(&r.package); }

    Ok(json!({
        "ok": true,
        "restored": chosen.name,
        "size": chosen.size,
        "safety_backup": if have_live {
            json!(format!("stickers.db.bak-{snap_ms}"))
        } else { json!(null) }
    }))
}