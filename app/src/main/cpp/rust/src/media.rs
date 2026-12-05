//! Native media encoders: anything -> WhatsApp sticker formats.
//!  - encode_image: JPEG/PNG/GIF/BMP/TIFF/TGA/ICO/WebP (or raw RGBA) -> 512x512 WebP.
//!    Animated GIFs become animated WebP (10 fps, <= 10 s).
//!  - encode_anim: raw RGBA frames (decoded video) -> animated WebP (10 fps,
//!    <= 10 s, <= 500 KB, with quality + fps fallback ladder).
//!  - encode_opus: raw s16le mono PCM -> Ogg Opus (libopus + custom Ogg muxer).

use serde::Deserialize;
use serde_json::{json, Value};
use std::fs;
use std::io::Cursor;
use std::os::raw::{c_float, c_int, c_void};

use crate::opus::ogg_crc;

extern "C" {
    // libwebp (vendored, compiled by build.rs)
    fn WebPEncodeRGBA(
        rgba: *const u8,
        width: c_int,
        height: c_int,
        stride: c_int,
        quality_factor: c_float,
        output: *mut *mut u8,
    ) -> usize;
    fn WebPFree(p: *mut c_void);

    // frames_shim.c
    fn wa_anim_encode_frames(
        frames: *const u8,
        fw: c_int,
        fh: c_int,
        count: c_int,
        src_fps: c_int,
        dst_fps: c_int,
        out_size: c_int,
        quality: c_float,
        max_duration_ms: c_int,
        out: *mut *mut u8,
        out_len: *mut usize,
    ) -> c_int;
    fn wa_anim_free(p: *mut u8);

    // libopus (vendored, compiled by build.rs)
    fn opus_encoder_create(
        fs: i32,
        channels: c_int,
        application: c_int,
        error: *mut c_int,
    ) -> *mut c_void;
    fn opus_encode(
        st: *mut c_void,
        pcm: *const i16,
        frame_size: c_int,
        data: *mut u8,
        max_data_bytes: i32,
    ) -> i32;
    fn opus_encoder_destroy(st: *mut c_void);
    fn opus_encoder_ctl(st: *mut c_void, request: c_int, ...) -> c_int;
}

const OPUS_APPLICATION_AUDIO: c_int = 2049;
const OPUS_SET_BITRATE_REQUEST: c_int = 4002;
const OPUS_SET_VBR_REQUEST: c_int = 4006;
const OPUS_GET_LOOKAHEAD_REQUEST: c_int = 4031;

fn d_size() -> i32 { 512 }
fn d_img_max() -> usize { 500_000 }
fn d_aud_max() -> usize { 1_000_000 }
fn d_fps() -> i32 { 10 }
fn d_ceiling() -> i32 { 10_000 }
fn d_bitrate() -> i32 { 64_000 }

// ------------------------------------------------------------------
// helpers
// ------------------------------------------------------------------

fn webp_encode_rgba(rgba: &[u8], size: i32, quality: f32) -> Result<Vec<u8>, String> {
    let mut out: *mut u8 = std::ptr::null_mut();
    let n = unsafe { WebPEncodeRGBA(rgba.as_ptr(), size, size, size * 4, quality, &mut out) };
    if n == 0 || out.is_null() {
        return Err("WebP encode failed".into());
    }
    let v = unsafe { std::slice::from_raw_parts(out, n) }.to_vec();
    unsafe { WebPFree(out as *mut c_void); }
    Ok(v)
}

fn fit_dims(w: u32, h: u32, size: u32) -> (u32, u32) {
    let s = (size as f64 / w as f64).min(size as f64 / h as f64);
    (
        ((w as f64 * s).round() as u32).clamp(1, size),
        ((h as f64 * s).round() as u32).clamp(1, size),
    )
}

/// Contain-fit (small images are scaled up, like the canvas) + centered on a
/// transparent size x size canvas.
fn compose_center(img: &image::RgbaImage, size: u32) -> image::RgbaImage {
    let (fw, fh) = fit_dims(img.width(), img.height(), size);
    let scaled = image::imageops::resize(img, fw, fh, image::imageops::FilterType::Lanczos3);
    let mut canvas = image::RgbaImage::new(size, size);
    let ox = (size - fw) / 2;
    let oy = (size - fh) / 2;
    image::imageops::overlay(&mut canvas, &scaled, ox as i64, oy as i64);
    canvas
}

/// Quality ladder, then fps fallback (10 -> 8 -> 6), until <= max_bytes.
fn encode_frames_ladder(
    frames: &[u8],
    fw: i32,
    fh: i32,
    count: i32,
    src_fps: i32,
    size: i32,
    max_bytes: usize,
    max_ms: i32,
) -> Result<(Vec<u8>, f32, i32), String> {
    let mut fps_list = vec![src_fps];
    for f in [8, 6] {
        if f < src_fps {
            fps_list.push(f);
        }
    }
    for fps in fps_list {
        for q in [70f32, 55.0, 40.0, 28.0, 18.0, 10.0] {
            let mut out: *mut u8 = std::ptr::null_mut();
            let mut out_len: usize = 0;
            let ok = unsafe {
                wa_anim_encode_frames(
                    frames.as_ptr(), fw, fh, count, src_fps, fps, size, q, max_ms,
                    &mut out, &mut out_len,
                )
            };
            if ok != 1 || out.is_null() || out_len == 0 {
                if !out.is_null() {
                    unsafe { wa_anim_free(out); }
                }
                return Err("animation encode failed".into());
            }
            let v = unsafe { std::slice::from_raw_parts(out, out_len) }.to_vec();
            unsafe { wa_anim_free(out); }
            if v.len() <= max_bytes {
                return Ok((v, q, fps));
            }
        }
    }
    Err("could not fit the 500 KB sticker limit — trim a shorter window".into())
}

// ------------------------------------------------------------------
// image -> static (or animated GIF -> animated) WebP
// ------------------------------------------------------------------

#[derive(Deserialize)]
struct ImgReq {
    #[serde(default)]
    src: Option<String>,
    #[serde(default)]
    rgba: Option<String>,
    #[serde(default)]
    width: i32,
    #[serde(default)]
    height: i32,
    out_webp: String,
    #[serde(default = "d_size")]
    size: i32,
    #[serde(default = "d_img_max")]
    max_bytes: usize,
}

pub fn encode_image(req: &str) -> Value {
    let r: ImgReq = match serde_json::from_str(req) {
        Ok(r) => r,
        Err(e) => return json!({ "ok": false, "error": e.to_string() }),
    };
    match encode_image_inner(r) {
        Ok(v) => v,
        Err(e) => json!({ "ok": false, "error": e }),
    }
}

fn encode_image_inner(r: ImgReq) -> Result<Value, String> {
    if r.size <= 0 || r.size > 1024 {
        return Err("bad output size".into());
    }
    let size = r.size as u32;

    let img: image::RgbaImage = if let Some(src) = &r.src {
        let data = fs::read(src).map_err(|e| format!("read src: {e}"))?;
        // Animated GIF -> animated WebP.
        if image::guess_format(&data).ok() == Some(image::ImageFormat::Gif) {
            if let Some(v) = gif_to_anim(&data, r.size, r.max_bytes, &r.out_webp)? {
                return Ok(v);
            }
        }
        image::load_from_memory(&data)
            .map_err(|e| format!("decode: {e}"))?
            .to_rgba8()
    } else if let Some(p) = &r.rgba {
        if r.width <= 0 || r.height <= 0 || r.width > 8192 || r.height > 8192 {
            return Err("bad rgba dimensions".into());
        }
        let b = fs::read(p).map_err(|e| format!("read rgba: {e}"))?;
        let expect = r.width as usize * r.height as usize * 4;
        if b.len() != expect {
            return Err(format!("rgba must be {expect} bytes, got {}", b.len()));
        }
        image::RgbaImage::from_raw(r.width as u32, r.height as u32, b)
            .ok_or_else(|| "bad rgba buffer".to_string())?
    } else {
        return Err("src or rgba required".into());
    };

    let canvas = compose_center(&img, size);
    let mut best: Vec<u8> = Vec::new();
    let mut best_q = 0f32;
    for q in [85f32, 70.0, 55.0, 40.0, 25.0, 15.0] {
        best = webp_encode_rgba(canvas.as_raw(), r.size, q)?;
        best_q = q;
        if best.len() <= r.max_bytes {
            break;
        }
    }
    fs::write(&r.out_webp, &best).map_err(|e| format!("write out: {e}"))?;
    Ok(json!({
        "ok": true,
        "bytes": best.len(),
        "quality": best_q,
        "animated": false
    }))
}

fn gif_to_anim(
    data: &[u8],
    size: i32,
    max_bytes: usize,
    out_path: &str,
) -> Result<Option<Value>, String> {
    use image::AnimationDecoder;
    let dec = image::codecs::gif::GifDecoder::new(Cursor::new(data))
        .map_err(|e| e.to_string())?;
    let frames = dec.into_frames().collect_frames().map_err(|e| e.to_string())?;
    if frames.len() <= 1 {
        return Ok(None);
    }
    if frames.len() > 2000 {
        return Err("too many GIF frames".into());
    }

    // Original timeline (ms).
    let mut starts: Vec<i64> = Vec::with_capacity(frames.len());
    let mut acc: i64 = 0;
    for f in &frames {
        starts.push(acc);
        let (n, d) = f.delay().numer_denom_ms();
        let ms = if d == 0 { 100 } else { (n / d).max(20) } as i64;
        acc += ms;
    }
    let total = acc.min(10_000);
    let count = ((total + 99) / 100).max(1) as usize;
    let sz = size as u32;

    // Resample to a uniform 10 fps RGBA sequence.
    let mut raw: Vec<u8> = Vec::with_capacity(count * sz as usize * sz as usize * 4);
    for i in 0..count {
        let t = i as i64 * 100;
        let idx = starts
            .partition_point(|&s| s <= t)
            .saturating_sub(1)
            .min(frames.len() - 1);
        let canvas = compose_center(frames[idx].buffer(), sz);
        raw.extend_from_slice(canvas.as_raw());
    }

    let (bytes, q, fps) =
        encode_frames_ladder(&raw, sz as i32, sz as i32, count as i32, 10, size, max_bytes, 10_000)?;
    fs::write(out_path, &bytes).map_err(|e| format!("write out: {e}"))?;
    Ok(Some(json!({
        "ok": true,
        "bytes": bytes.len(),
        "quality": q,
        "fps": fps,
        "animated": true
    })))
}

// ------------------------------------------------------------------
// raw video frames -> animated WebP
// ------------------------------------------------------------------

#[derive(Deserialize)]
struct AnimReq {
    frames_path: String,
    frame_width: i32,
    frame_height: i32,
    frame_count: i32,
    #[serde(default = "d_fps")]
    fps: i32,
    out_webp: String,
    #[serde(default = "d_size")]
    size: i32,
    #[serde(default = "d_img_max")]
    max_bytes: usize,
    #[serde(default = "d_ceiling")]
    max_duration_ms: i32,
}

pub fn encode_anim(req: &str) -> Value {
    let r: AnimReq = match serde_json::from_str(req) {
        Ok(r) => r,
        Err(e) => return json!({ "ok": false, "error": e.to_string() }),
    };
    match encode_anim_inner(r) {
        Ok(v) => v,
        Err(e) => json!({ "ok": false, "error": e }),
    }
}

fn encode_anim_inner(r: AnimReq) -> Result<Value, String> {
    if r.size <= 0 || r.size > 1024 {
        return Err("bad output size".into());
    }
    if r.frame_width <= 0 || r.frame_height <= 0
        || r.frame_width > r.size || r.frame_height > r.size
    {
        return Err("bad frame dimensions".into());
    }
    if r.frame_count <= 0 || r.frame_count > 1000 {
        return Err("bad frame count".into());
    }
    if r.fps <= 0 || r.fps > 30 {
        return Err("bad fps".into());
    }
    let data = fs::read(&r.frames_path).map_err(|e| format!("read frames: {e}"))?;
    let expect = r.frame_width as usize * r.frame_height as usize * 4 * r.frame_count as usize;
    if data.len() != expect {
        return Err(format!("frames must be {expect} bytes, got {}", data.len()));
    }
    if data.len() > 256 * 1024 * 1024 {
        return Err("frames buffer too large".into());
    }
    let (bytes, q, fps) = encode_frames_ladder(
        &data,
        r.frame_width,
        r.frame_height,
        r.frame_count,
        r.fps,
        r.size,
        r.max_bytes,
        r.max_duration_ms,
    )?;
    fs::write(&r.out_webp, &bytes).map_err(|e| format!("write out: {e}"))?;
    Ok(json!({
        "ok": true,
        "bytes": bytes.len(),
        "quality": q,
        "fps": fps,
        "animated": true
    }))
}

// ------------------------------------------------------------------
// raw PCM -> Ogg Opus
// ------------------------------------------------------------------

#[derive(Deserialize)]
struct OpusReq {
    pcm_path: String,
    sample_rate: u32,
    out_opus: String,
    #[serde(default = "d_ceiling")]
    max_duration_ms: i32,
    #[serde(default = "d_aud_max")]
    max_bytes: usize,
    #[serde(default = "d_bitrate")]
    bitrate: i32,
}

pub fn encode_opus(req: &str) -> Value {
    let r: OpusReq = match serde_json::from_str(req) {
        Ok(r) => r,
        Err(e) => return json!({ "ok": false, "error": e.to_string() }),
    };
    match encode_opus_inner(r) {
        Ok(v) => v,
        Err(e) => json!({ "ok": false, "error": e }),
    }
}

fn encode_opus_inner(r: OpusReq) -> Result<Value, String> {
    if !(8000..=192000).contains(&r.sample_rate) {
        return Err("bad sample rate".into());
    }
    let pcm = fs::read(&r.pcm_path).map_err(|e| format!("read pcm: {e}"))?;
    if pcm.len() < 2 || pcm.len() % 2 != 0 {
        return Err("bad PCM (expected s16le mono)".into());
    }
    let mut samples: Vec<i16> = pcm
        .chunks_exact(2)
        .map(|c| i16::from_le_bytes([c[0], c[1]]))
        .collect();
    if samples.is_empty() {
        return Err("empty PCM".into());
    }
    if r.sample_rate != 48000 {
        samples = resample_linear(&samples, r.sample_rate);
    }

    // max_duration_ms <= 0 means "no duration limit".
    if r.max_duration_ms > 0 {
        let max_samples = r.max_duration_ms as u64 * 48;
        if (samples.len() as u64) > max_samples {
            samples.truncate(max_samples as usize);
        }
    }
    let total = samples.len();

    // max_bytes <= 0 means "no size limit".
    let cap_bytes = r.max_bytes > 0;
    let mut best: Option<Vec<u8>> = None;
    for br in [r.bitrate.clamp(16000, 128000), 48000, 32000, 24000] {
        let bytes = opus_encode_ogg(&samples, r.sample_rate, br)?;
        let fits = !cap_bytes || bytes.len() <= r.max_bytes;
        best = Some(bytes);
        if fits {
            break;
        }
    }
    let bytes = best.ok_or("opus encode failed")?;
    if cap_bytes && bytes.len() > r.max_bytes {
        return Err("audio too large for a sticker".into());
    }
    fs::write(&r.out_opus, &bytes).map_err(|e| format!("write opus: {e}"))?;
    Ok(json!({
        "ok": true,
        "bytes": bytes.len(),
        "duration_ms": (total as u64 * 1000) / 48000
    }))
}

fn resample_linear(input: &[i16], rate: u32) -> Vec<i16> {
    if input.is_empty() {
        return Vec::new();
    }
    let n = ((input.len() as u64 * 48000) / rate as u64) as usize;
    let mut out = Vec::with_capacity(n);
    let step = rate as f64 / 48000.0;
    let last = input.len() - 1;
    for i in 0..n {
        let pos = i as f64 * step;
        let i0 = (pos.floor() as usize).min(last);
        let i1 = (i0 + 1).min(last);
        let frac = pos - i0 as f64;
        let a = input[i0] as f64;
        let b = input[i1] as f64;
        out.push((a + (b - a) * frac).round().clamp(-32768.0, 32767.0) as i16);
    }
    out
}

/// One complete Opus packet per Ogg page (packets are small).
fn write_page(out: &mut Vec<u8>, payload: &[u8], granule: i64, flags: u8, serial: u32, seq: u32) {
    let mut lacing: Vec<u8> = Vec::new();
    let mut rem = payload.len();
    while rem >= 255 {
        lacing.push(255);
        rem -= 255;
    }
    lacing.push(rem as u8); // terminating lacing (< 255) => complete packet
    let start = out.len();
    out.extend(b"OggS");
    out.push(0); // version
    out.push(flags);
    out.extend(granule.to_le_bytes());
    out.extend(serial.to_le_bytes());
    out.extend(seq.to_le_bytes());
    out.extend(0u32.to_le_bytes()); // CRC placeholder
    out.push(lacing.len() as u8);
    out.extend(&lacing);
    out.extend(payload);
    let crc = ogg_crc(&out[start..]);
    let co = start + 22;
    out[co..co + 4].copy_from_slice(&crc.to_le_bytes());
}

fn opus_encode_ogg(samples: &[i16], input_rate: u32, bitrate: i32) -> Result<Vec<u8>, String> {
    unsafe {
        let mut err: c_int = 0;
        let enc = opus_encoder_create(48000, 1, OPUS_APPLICATION_AUDIO, &mut err);
        if err != 0 || enc.is_null() {
            return Err(format!("opus_encoder_create: {err}"));
        }
        if opus_encoder_ctl(enc, OPUS_SET_BITRATE_REQUEST, bitrate) != 0 {
            opus_encoder_destroy(enc);
            return Err("opus set bitrate failed".into());
        }
        opus_encoder_ctl(enc, OPUS_SET_VBR_REQUEST, 1);
        let mut lookahead: i32 = 0;
        opus_encoder_ctl(enc, OPUS_GET_LOOKAHEAD_REQUEST, &mut lookahead as *mut i32);
        let pre_skip: u16 = if lookahead > 0 && lookahead <= 65535 { lookahead as u16 } else { 312 };

        let serial: u32 = rand::random();
        let mut out: Vec<u8> = Vec::new();
        let mut seq: u32 = 0;

        // OpusHead (19 bytes, mapping family 0 = mono/stereo RTP order).
        let mut head = Vec::with_capacity(19);
        head.extend(b"OpusHead");
        head.push(1); // version
        head.push(1); // channels (mono)
        head.extend(pre_skip.to_le_bytes());
        head.extend(input_rate.to_le_bytes());
        head.extend(0i16.to_le_bytes()); // output gain
        head.push(0); // mapping family
        write_page(&mut out, &head, 0, 0x02, serial, seq); // BOS
        seq += 1;

        // OpusTags.
        let vendor = b"WAStickerAudioCreator";
        let mut tags = Vec::new();
        tags.extend(b"OpusTags");
        tags.extend((vendor.len() as u32).to_le_bytes());
        tags.extend(vendor);
        tags.extend(0u32.to_le_bytes()); // no comments
        write_page(&mut out, &tags, 0, 0, serial, seq);
        seq += 1;

        // Audio: 20 ms frames (960 samples @ 48 kHz).
        let frame = 960usize;
        let total = samples.len();
        let nframes = (total + frame - 1) / frame;
        let mut pkt = vec![0u8; 4000];
        let mut done = 0usize;
        for i in 0..nframes {
            let mut chunk = [0i16; 960];
            let n = (total - done).min(frame);
            chunk[..n].copy_from_slice(&samples[done..done + n]);
            let len = opus_encode(enc, chunk.as_ptr(), frame as c_int, pkt.as_mut_ptr(), pkt.len() as i32);
            if len < 0 {
                opus_encoder_destroy(enc);
                return Err(format!("opus_encode: {len}"));
            }
            done += n;
            // Final granule reflects real samples; padding is discarded by the decoder.
            let granule = pre_skip as i64 + done as i64;
            let flags = if i == nframes - 1 { 0x04 } else { 0 };
            write_page(&mut out, &pkt[..len as usize], granule, flags, serial, seq);
            seq += 1;
        }
        opus_encoder_destroy(enc);
        Ok(out)
    }
}