package com.marinov.wastickeraudiocreator.stickers

/** JNI bridge to the native Rust encoders (any format -> WebP / Opus). */
object MediaEncoder {
    init {
        System.loadLibrary("wa_bridge")
    }

    external fun nativeEncodeImage(requestJson: String): String
    external fun nativeEncodeAnim(requestJson: String): String
    external fun nativeEncodeOpus(requestJson: String): String
    external fun nativeTrimOpus(requestJson: String): String
}