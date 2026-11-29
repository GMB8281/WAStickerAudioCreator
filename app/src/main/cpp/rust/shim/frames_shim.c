/* Encode an animated WebP from raw RGBA frames (video / GIF import).
 * Frames are uniform fw x fh, sampled at src_fps; the shim resamples to
 * dst_fps, centers each frame on a transparent out_size x out_size canvas
 * and loops forever (WhatsApp animated sticker semantics). */
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include "src/webp/encode.h"
#include "src/webp/mux.h"

int wa_anim_encode_frames(const uint8_t* frames, int fw, int fh, int count,
                          int src_fps, int dst_fps, int out_size, float quality,
                          int max_duration_ms, uint8_t** out, size_t* out_len) {
    *out = NULL;
    *out_len = 0;
    if (!frames || fw <= 0 || fh <= 0 || count <= 0 || out_size <= 0) return 0;
    if (fw > out_size || fh > out_size) return 0;
    if (src_fps <= 0) src_fps = 10;
    if (dst_fps <= 0 || dst_fps > src_fps) dst_fps = src_fps;

    int total_ms = (int)((int64_t)count * 1000 / src_fps);
    if (max_duration_ms > 0 && total_ms > max_duration_ms) total_ms = max_duration_ms;
    if (total_ms <= 0) return 0;

    const int frame_dur = 1000 / dst_fps;
    int out_frames = (total_ms + frame_dur - 1) / frame_dur;
    if (out_frames <= 0) out_frames = 1;

    WebPAnimEncoderOptions eopts;
    if (!WebPAnimEncoderOptionsInit(&eopts)) return 0;
    eopts.allow_mixed = 1;
    eopts.minimize_size = 0;
    eopts.verbose = 0;
    eopts.anim_params.loop_count = 0;   /* infinite loop */
    eopts.anim_params.bgcolor = 0;      /* transparent canvas */

    WebPAnimEncoder* enc = WebPAnimEncoderNew(out_size, out_size, &eopts);
    if (!enc) return 0;

    WebPConfig cfg;
    if (!WebPConfigPreset(&cfg, WEBP_PRESET_DEFAULT, quality)) {
        WebPAnimEncoderDelete(enc);
        return 0;
    }
    cfg.method = 4;
    cfg.thread_level = 0;

    const size_t canvas_bytes = (size_t)out_size * out_size * 4;
    uint8_t* canvas = (uint8_t*)malloc(canvas_bytes);
    if (!canvas) {
        WebPAnimEncoderDelete(enc);
        return 0;
    }
    const int offx = (out_size - fw) / 2;
    const int offy = (out_size - fh) / 2;

    int ok = 1;
    int timestamp = 0;
    for (int i = 0; ok && i < out_frames; ++i) {
        const int t = i * frame_dur;
        int src_idx = (int)((int64_t)t * src_fps / 1000);
        if (src_idx >= count) src_idx = count - 1;

        memset(canvas, 0, canvas_bytes);
        for (int y = 0; y < fh; ++y) {
            memcpy(canvas + ((size_t)(y + offy) * out_size + offx) * 4,
                   frames + ((size_t)src_idx * fh + y) * fw * 4,
                   (size_t)fw * 4);
        }

        int dur = frame_dur;
        if (i == out_frames - 1) {
            const int remaining = total_ms - (out_frames - 1) * frame_dur;
            if (remaining > 0) dur = remaining;
        }

        WebPPicture pic;
        if (!WebPPictureInit(&pic)) { ok = 0; break; }
        pic.width = out_size;
        pic.height = out_size;
        pic.use_argb = 1;
        if (!WebPPictureImportRGBA(&pic, canvas, out_size * 4)) {
            WebPPictureFree(&pic);
            ok = 0;
            break;
        }
        if (!WebPAnimEncoderAdd(enc, &pic, timestamp, &cfg)) {
            WebPPictureFree(&pic);
            ok = 0;
            break;
        }
        WebPPictureFree(&pic);
        timestamp += dur;
    }
    free(canvas);

    if (ok && !WebPAnimEncoderAdd(enc, NULL, timestamp, NULL)) ok = 0;

    WebPData assembled = { NULL, 0 };
    if (ok && !WebPAnimEncoderAssemble(enc, &assembled)) ok = 0;
    if (ok && assembled.bytes && assembled.size > 0) {
        *out = (uint8_t*)malloc(assembled.size);
        if (*out) {
            memcpy(*out, assembled.bytes, assembled.size);
            *out_len = assembled.size;
        } else {
            ok = 0;
        }
    } else {
        ok = 0;
    }
    WebPDataClear(&assembled);
    WebPAnimEncoderDelete(enc);
    return (ok && *out != NULL) ? 1 : 0;
}