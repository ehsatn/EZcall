#include <jni.h>
#include <stdint.h>
#include <opus.h>

JNIEXPORT jlong JNICALL Java_app_ezcall_android_NativeCallOpus_open(JNIEnv *env, jobject self, jint bitrate) {
    int error;
    OpusEncoder *encoder = opus_encoder_create(48000, 1, OPUS_APPLICATION_VOIP, &error);
    if (!encoder) return 0;
    if (opus_encoder_ctl(encoder, OPUS_SET_BITRATE(bitrate)) != OPUS_OK ||
        opus_encoder_ctl(encoder, OPUS_SET_VBR(0)) != OPUS_OK) {
        opus_encoder_destroy(encoder);
        return 0;
    }
    return (jlong)(intptr_t)encoder;
}

JNIEXPORT jint JNICALL Java_app_ezcall_android_NativeCallOpus_encodeFrame(
        JNIEnv *env, jobject self, jlong state, jbyteArray pcm, jbyteArray packet) {
    opus_int16 samples[960];
    unsigned char output[96];
    const int limit = (*env)->GetArrayLength(env, packet);
    if (!state || (*env)->GetArrayLength(env, pcm) != sizeof(samples) ||
        limit < 1 || limit > sizeof(output)) return OPUS_BAD_ARG;
    (*env)->GetByteArrayRegion(env, pcm, 0, sizeof(samples), (jbyte *)samples);
    const int written = opus_encode((OpusEncoder *)(intptr_t)state, samples, 960, output, limit);
    if (written > 0) (*env)->SetByteArrayRegion(env, packet, 0, written, (const jbyte *)output);
    return written;
}

JNIEXPORT void JNICALL Java_app_ezcall_android_NativeCallOpus_close(JNIEnv *env, jobject self, jlong state) {
    opus_encoder_destroy((OpusEncoder *)(intptr_t)state);
}
