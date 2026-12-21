#include <jni.h>
#include <stdint.h>
#include <opus.h>

static int configure_encoder(OpusEncoder *encoder, int bitrate) {
    if (opus_encoder_ctl(encoder, OPUS_SET_BITRATE(bitrate)) != OPUS_OK ||
        opus_encoder_ctl(encoder, OPUS_SET_VBR(1)) != OPUS_OK ||
        opus_encoder_ctl(encoder, OPUS_SET_VBR_CONSTRAINT(1)) != OPUS_OK ||
        opus_encoder_ctl(encoder, OPUS_SET_COMPLEXITY(8)) != OPUS_OK ||
        opus_encoder_ctl(encoder, OPUS_SET_SIGNAL(OPUS_SIGNAL_VOICE)) != OPUS_OK ||
        opus_encoder_ctl(encoder, OPUS_SET_BANDWIDTH(OPUS_BANDWIDTH_FULLBAND)) != OPUS_OK ||
        opus_encoder_ctl(encoder, OPUS_SET_INBAND_FEC(1)) != OPUS_OK ||
        opus_encoder_ctl(encoder, OPUS_SET_PACKET_LOSS_PERC(10)) != OPUS_OK ||
        opus_encoder_ctl(encoder, OPUS_SET_DTX(0)) != OPUS_OK) return 0;
    return 1;
}

JNIEXPORT jlong JNICALL Java_app_ezcall_android_NativeCallOpus_open(JNIEnv *env, jobject self, jint bitrate) {
    int error;
    OpusEncoder *encoder = opus_encoder_create(48000, 1, OPUS_APPLICATION_VOIP, &error);
    if (!encoder) return 0;
    if (!configure_encoder(encoder, bitrate)) {
        opus_encoder_destroy(encoder);
        return 0;
    }
    return (jlong)(intptr_t)encoder;
}

JNIEXPORT jint JNICALL Java_app_ezcall_android_NativeCallOpus_encodeFrame(
        JNIEnv *env, jobject self, jlong state, jbyteArray pcm, jbyteArray packet) {
    opus_int16 samples[960];
    unsigned char output[1275];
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

JNIEXPORT jlong JNICALL Java_app_ezcall_android_NativeCallOpus_00024Decoder_open(JNIEnv *env, jobject self) {
    int error;
    return (jlong)(intptr_t)opus_decoder_create(48000, 1, &error);
}

JNIEXPORT jboolean JNICALL Java_app_ezcall_android_NativeCallOpus_00024Decoder_decodeFrame(
        JNIEnv *env, jobject self, jlong state, jbyteArray packet, jbyteArray pcm) {
    unsigned char input[1275];
    opus_int16 samples[960];
    const int size = (*env)->GetArrayLength(env, packet);
    if (!state || size < 1 || size > sizeof(input) ||
        (*env)->GetArrayLength(env, pcm) != sizeof(samples)) return JNI_FALSE;
    (*env)->GetByteArrayRegion(env, packet, 0, size, (jbyte *)input);
    if ((*env)->ExceptionCheck(env) ||
        opus_packet_get_nb_samples(input, size, 48000) != 960) return JNI_FALSE;
    const int decoded = opus_decode((OpusDecoder *)(intptr_t)state, input, size, samples, 960, 0);
    if (decoded != 960) return JNI_FALSE;
    (*env)->SetByteArrayRegion(env, pcm, 0, sizeof(samples), (const jbyte *)samples);
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL Java_app_ezcall_android_NativeCallOpus_00024Decoder_decodeFecFrame(
        JNIEnv *env, jobject self, jlong state, jbyteArray packet, jbyteArray pcm) {
    unsigned char input[1275];
    opus_int16 samples[960];
    const int size = (*env)->GetArrayLength(env, packet);
    if (!state || size < 1 || size > sizeof(input) ||
        (*env)->GetArrayLength(env, pcm) != sizeof(samples)) return JNI_FALSE;
    (*env)->GetByteArrayRegion(env, packet, 0, size, (jbyte *)input);
    if ((*env)->ExceptionCheck(env)) return JNI_FALSE;
    // decode_fec=1 recovers the previous lost frame, or falls back to PLC when no FEC is present.
    const int decoded = opus_decode((OpusDecoder *)(intptr_t)state, input, size, samples, 960, 1);
    if (decoded != 960) return JNI_FALSE;
    (*env)->SetByteArrayRegion(env, pcm, 0, sizeof(samples), (const jbyte *)samples);
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL Java_app_ezcall_android_NativeCallOpus_00024Decoder_concealFrame(
        JNIEnv *env, jobject self, jlong state, jbyteArray pcm) {
    opus_int16 samples[960];
    if (!state || (*env)->GetArrayLength(env, pcm) != sizeof(samples)) return JNI_FALSE;
    const int decoded = opus_decode((OpusDecoder *)(intptr_t)state, NULL, 0, samples, 960, 0);
    if (decoded != 960) return JNI_FALSE;
    (*env)->SetByteArrayRegion(env, pcm, 0, sizeof(samples), (const jbyte *)samples);
    return JNI_TRUE;
}

JNIEXPORT void JNICALL Java_app_ezcall_android_NativeCallOpus_00024Decoder_close(JNIEnv *env, jobject self, jlong state) {
    opus_decoder_destroy((OpusDecoder *)(intptr_t)state);
}
