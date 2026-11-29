#include <jni.h>

extern "C" {
char* wa_root_status();
char* wa_env_check(const char* req);
char* wa_inject_pack(const char* req);
char* wa_inject_favorite(const char* req);
char* wa_remove_pack(const char* req);
char* wa_overlay_animated(const char* req);
char* wa_encode_image(const char* req);
char* wa_encode_anim(const char* req);
char* wa_encode_opus(const char* req);
char* wa_trim_opus(const char* req);
char* wa_list_backups(const char* req);
char* wa_restore_backup(const char* req);
void  wa_free_string(char* p);
}

static jstring wrap(JNIEnv* env, char* res) {
    jstring s = env->NewStringUTF(res ? res : "{\"ok\":false,\"error\":\"null native result\"}");
    wa_free_string(res);
    return s;
}

static jstring call1(JNIEnv* env, jstring req, char* (*fn)(const char*)) {
    const char* c = env->GetStringUTFChars(req, nullptr);
    char* r = fn(c ? c : "");
    env->ReleaseStringUTFChars(req, c);
    return wrap(env, r);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_marinov_wastickeraudiocreator_whatsapp_WhatsAppBridge_nativeRootStatus(JNIEnv* env, jobject) {
    return wrap(env, wa_root_status());
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_marinov_wastickeraudiocreator_whatsapp_WhatsAppBridge_nativeEnvCheck(JNIEnv* env, jobject, jstring req) {
    return call1(env, req, wa_env_check);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_marinov_wastickeraudiocreator_whatsapp_WhatsAppBridge_nativeInjectPack(JNIEnv* env, jobject, jstring req) {
    return call1(env, req, wa_inject_pack);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_marinov_wastickeraudiocreator_whatsapp_WhatsAppBridge_nativeInjectFavorite(JNIEnv* env, jobject, jstring req) {
    return call1(env, req, wa_inject_favorite);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_marinov_wastickeraudiocreator_whatsapp_WhatsAppBridge_nativeRemovePack(JNIEnv* env, jobject, jstring req) {
    return call1(env, req, wa_remove_pack);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_marinov_wastickeraudiocreator_whatsapp_WhatsAppBridge_nativeListBackups(JNIEnv* env, jobject, jstring req) {
    return call1(env, req, wa_list_backups);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_marinov_wastickeraudiocreator_whatsapp_WhatsAppBridge_nativeRestoreBackup(JNIEnv* env, jobject, jstring req) {
    return call1(env, req, wa_restore_backup);
}

// stickers module: image processing entry point (same .so, separate JNI class).
extern "C" JNIEXPORT jstring JNICALL
Java_com_marinov_wastickeraudiocreator_stickers_AnimatedWebp_nativeOverlayAnimated(JNIEnv* env, jobject, jstring req) {
    return call1(env, req, wa_overlay_animated);
}

// media module: native encoders (any format -> WebP / Opus).
extern "C" JNIEXPORT jstring JNICALL
Java_com_marinov_wastickeraudiocreator_stickers_MediaEncoder_nativeEncodeImage(JNIEnv* env, jobject, jstring req) {
    return call1(env, req, wa_encode_image);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_marinov_wastickeraudiocreator_stickers_MediaEncoder_nativeEncodeAnim(JNIEnv* env, jobject, jstring req) {
    return call1(env, req, wa_encode_anim);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_marinov_wastickeraudiocreator_stickers_MediaEncoder_nativeEncodeOpus(JNIEnv* env, jobject, jstring req) {
    return call1(env, req, wa_encode_opus);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_marinov_wastickeraudiocreator_stickers_MediaEncoder_nativeTrimOpus(JNIEnv* env, jobject, jstring req) {
    return call1(env, req, wa_trim_opus);
}