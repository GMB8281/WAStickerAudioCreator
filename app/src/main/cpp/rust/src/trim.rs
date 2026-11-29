//! Ogg Opus interval trimming exposed to Kotlin (page surgery, no re-encode).
//! Always relative to the ORIGINAL file, so re-trimming is never cumulative.

use serde::Deserialize;
use serde_json::{json, Value};
use std::fs;

use crate::opus;

fn d_ceiling() -> i32 { 10_000 }

#[derive(Deserialize)]
struct Req {
    src_opus: String,
    out_opus: String,
    #[serde(default)]
    start_ms: u64,
    #[serde(default)]
    end_ms: u64,
    #[serde(default = "d_ceiling")]
    max_duration_ms: i32,
}

pub fn trim(req: &str) -> Value {
    let r: Req = match serde_json::from_str(req) {
        Ok(r) => r,
        Err(e) => return json!({ "ok": false, "error": e.to_string() }),
    };
    match inner(r) {
        Ok(v) => v,
        Err(e) => json!({ "ok": false, "error": e }),
    }
}

fn inner(r: Req) -> Result<Value, String> {
    let data = fs::read(&r.src_opus).map_err(|e| format!("read opus: {e}"))?;
    let total = opus::duration_ms(&data);
    if total == 0 {
        return Err("not a valid Ogg Opus file".into());
    }
    let ceiling = r.max_duration_ms.max(1) as u64;
    let start = r.start_ms.min(total - 1);
    let mut end = if r.end_ms == 0 { total } else { r.end_ms.min(total) };
    if end <= start {
        end = (start + 1).min(total);
    }
    if end - start > ceiling {
        end = start + ceiling;
    }

    // Whole file: just copy (keeps the original pages/granules untouched).
    if start == 0 && end >= total {
        fs::write(&r.out_opus, &data).map_err(|e| format!("write opus: {e}"))?;
        return Ok(json!({
            "ok": true, "bytes": data.len(), "duration_ms": total, "trimmed": false
        }));
    }

    let out = opus::trim_interval(&data, start, end)?;
    fs::write(&r.out_opus, &out).map_err(|e| format!("write opus: {e}"))?;
    Ok(json!({
        "ok": true, "bytes": out.len(), "duration_ms": end - start, "trimmed": true
    }))
}