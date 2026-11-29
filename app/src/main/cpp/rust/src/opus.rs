//! Ogg Opus helpers: duration and SAMPLE-ACCURATE interval trimming.
//!
//! Trimming keeps whole Ogg pages (no re-encode) but makes the cut exact by:
//!   * rewriting OpusHead `pre_skip` so the decoder discards precisely the
//!     leading samples that belong before `start_ms`;
//!   * setting the granule of the last kept page to the exact end, so the
//!     decoder drops the trailing samples after `end_ms`.

pub(crate) fn ogg_crc(data: &[u8]) -> u32 {
    let mut crc: u32 = 0;
    for &byte in data {
        crc ^= (byte as u32) << 24;
        for _ in 0..8 {
            crc = if crc & 0x80000000 != 0 {
                (crc << 1) ^ 0x04c11db7
            } else {
                crc << 1
            };
        }
    }
    crc
}

struct Page {
    start: usize,
    end: usize,
    granule: i64,
    nsegs: usize,
}

fn parse_pages(data: &[u8]) -> Vec<Page> {
    let mut pages = Vec::new();
    let mut pos = 0usize;
    while pos + 27 <= data.len() {
        if &data[pos..pos + 4] != b"OggS" {
            pos += 1;
            continue;
        }
        let granule = i64::from_le_bytes(
            data[pos + 6..pos + 14].try_into().unwrap_or([0u8; 8]),
        );
        let nsegs = data[pos + 26] as usize;
        let seg_table = pos + 27;
        if seg_table + nsegs > data.len() {
            break;
        }
        let mut body = 0usize;
        for i in 0..nsegs {
            body += data[seg_table + i] as usize;
        }
        let end = seg_table + nsegs + body;
        if end > data.len() {
            break;
        }
        pages.push(Page { start: pos, end, granule, nsegs });
        pos = end;
    }
    pages
}

fn find_pre_skip(data: &[u8]) -> u32 {
    if let Some(idx) = data.windows(8).position(|w| w == b"OpusHead") {
        if idx + 12 <= data.len() {
            return u16::from_le_bytes([data[idx + 10], data[idx + 11]]) as u32;
        }
    }
    0
}

pub fn duration_ms(data: &[u8]) -> u64 {
    if data.len() < 27 || &data[0..4] != b"OggS" {
        return 0;
    }
    let pre_skip = find_pre_skip(data) as i64;
    let pages = parse_pages(data);
    let mut last_granule: i64 = 0;
    for p in &pages {
        if p.granule > 0 {
            last_granule = p.granule;
        }
    }
    if last_granule <= pre_skip {
        return 0;
    }
    let samples = last_granule - pre_skip;
    (samples as u64 * 1000) / 48000
}

/// Append a page with patched granule / sequence / EOS and a fresh CRC.
/// When `new_pre_skip` is Some, the OpusHead pre-skip field is rewritten too.
fn push_page(
    out: &mut Vec<u8>,
    data: &[u8],
    p: &Page,
    granule: i64,
    seq: u32,
    eos: bool,
    new_pre_skip: Option<u16>,
) {
    let off = out.len();
    out.extend_from_slice(&data[p.start..p.end]);

    if let Some(ps) = new_pre_skip {
        let body = off + 27 + p.nsegs;
        if body + 12 <= out.len() && &out[body..body + 8] == b"OpusHead" {
            out[body + 10..body + 12].copy_from_slice(&ps.to_le_bytes());
        }
    }

    out[off + 6..off + 14].copy_from_slice(&granule.to_le_bytes());
    out[off + 18..off + 22].copy_from_slice(&seq.to_le_bytes());
    if eos {
        out[off + 5] |= 0x04;
    }
    for i in 0..4 {
        out[off + 22 + i] = 0;
    }
    let crc = ogg_crc(&out[off..]);
    out[off + 22..off + 26].copy_from_slice(&crc.to_le_bytes());
}

pub fn trim_interval(data: &[u8], start_ms: u64, end_ms: u64) -> Result<Vec<u8>, String> {
    if data.len() < 27 || &data[0..4] != b"OggS" {
        return Err("not Ogg".into());
    }
    let pre_skip = find_pre_skip(data) as i64;
    let start_samples = pre_skip + (start_ms as i64 * 48000) / 1000;
    let end_samples = pre_skip + (end_ms as i64 * 48000) / 1000;
    if end_samples <= start_samples {
        return Err("empty interval".into());
    }

    let pages = parse_pages(data);
    if pages.len() < 3 {
        return Err("too few Ogg pages".into());
    }

    // `base` = samples produced before the first kept page (0 if we keep from
    // the very first audio page). The kept stream therefore starts at `base`.
    let mut base: i64 = 0;
    let mut first_idx: Option<usize> = None;
    for (i, p) in pages.iter().enumerate().skip(2) {
        if p.granule <= 0 {
            continue;
        }
        if p.granule < start_samples {
            base = p.granule;
        } else {
            first_idx = Some(i);
            break;
        }
    }
    let first_idx = first_idx.ok_or("no audio pages in interval")?;

    // Include the page that CROSSES end_samples so its tail can be trimmed
    // by the granule (instead of rounding the end down to a page boundary).
    let mut last_idx = pages.len() - 1;
    for (i, p) in pages.iter().enumerate().skip(first_idx) {
        if p.granule >= end_samples {
            last_idx = i;
            break;
        }
    }
    if last_idx < first_idx {
        last_idx = first_idx;
    }

    // Discard exactly the samples between `base` and the requested start.
    let new_pre_skip = start_samples - base;
    if new_pre_skip < 0 || new_pre_skip > 65535 {
        return Err("trim offset out of range".into());
    }
    let natural_last = pages[last_idx].granule - base;
    let target_last = (end_samples - base).min(natural_last).max(new_pre_skip + 1);

    let mut out: Vec<u8> = Vec::new();
    let mut seq: u32 = 0;

    push_page(&mut out, data, &pages[0], 0, seq, false, Some(new_pre_skip as u16));
    seq += 1;
    push_page(&mut out, data, &pages[1], 0, seq, false, None);
    seq += 1;

    for i in first_idx..=last_idx {
        let p = &pages[i];
        let g = if i == last_idx {
            target_last
        } else if p.granule < 0 {
            -1 // packet continued on the next page
        } else {
            p.granule - base
        };
        push_page(&mut out, data, p, g, seq, i == last_idx, None);
        seq += 1;
    }
    Ok(out)
}