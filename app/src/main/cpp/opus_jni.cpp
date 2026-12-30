#include <jni.h>
#include <cstdint>
#include <memory>

#include "opus.h"

namespace {

// The opaque handle handed to Kotlin points at one of these wrappers, not
// directly at the libopus state. Storing the creation parameters lets the
// encode/decode entry points validate frame_samples against the actual
// channel count (frame_samples <= array_length / channels) instead of
// trusting the caller: with a stereo codec, a mono-sized array must be
// rejected rather than overrun by opus_encode/opus_decode.
struct EncoderHandle {
    OpusEncoder* encoder;
    int sample_rate;
    int channels;
};

struct DecoderHandle {
    OpusDecoder* decoder;
    int sample_rate;
    int channels;
};

template <typename T>
jlong toHandle(T* ptr) {
    return static_cast<jlong>(reinterpret_cast<intptr_t>(ptr));
}

template <typename T>
T* fromHandle(jlong handle) {
    return reinterpret_cast<T*>(static_cast<intptr_t>(handle));
}

bool isSupportedSampleRate(jint sample_rate) {
    switch (sample_rate) {
        case 8000:
        case 12000:
        case 16000:
        case 24000:
        case 48000:
            return true;
        default:
            return false;
    }
}

bool isSupportedChannels(jint channels) {
    return channels == 1 || channels == 2;
}

// libopus only accepts frame durations of 2.5/5/10/20/40/60 ms, i.e.
// frame_samples * 400 / sample_rate must be one of 1/2/4/8/16/24.
// Checking here keeps a bogus frame size from reaching libopus at all.
bool isValidFrameSamples(jint frame_samples, int sample_rate) {
    if (frame_samples <= 0 || sample_rate <= 0) return false;
    const int64_t scaled = static_cast<int64_t>(frame_samples) * 400;
    if (scaled % sample_rate != 0) return false;
    switch (scaled / sample_rate) {
        case 1:   // 2.5 ms
        case 2:   // 5 ms
        case 4:   // 10 ms
        case 8:   // 20 ms
        case 16:  // 40 ms
        case 24:  // 60 ms
            return true;
        default:
            return false;
    }
}

}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_com_hamseda_walkie_audio_NativeOpusCodec_nativeCreateEncoder(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jint sample_rate,
    jint channels,
    jint bitrate_bps,
    jint complexity) {
    // Re-validate natively; never trust the Kotlin wrapper alone.
    if (!isSupportedSampleRate(sample_rate) || !isSupportedChannels(channels) ||
        bitrate_bps < 500 || bitrate_bps > 512000 ||
        complexity < 0 || complexity > 10) {
        return 0;
    }
    int error = OPUS_OK;
    OpusEncoder* encoder = opus_encoder_create(
        sample_rate,
        channels,
        OPUS_APPLICATION_VOIP,
        &error);
    if (encoder == nullptr || error != OPUS_OK) {
        if (encoder != nullptr) opus_encoder_destroy(encoder);
        return 0;
    }

    const int bitrate_result = opus_encoder_ctl(encoder, OPUS_SET_BITRATE(bitrate_bps));
    const int complexity_result = opus_encoder_ctl(encoder, OPUS_SET_COMPLEXITY(complexity));
    const int signal_result = opus_encoder_ctl(encoder, OPUS_SET_SIGNAL(OPUS_SIGNAL_VOICE));
    const int vbr_result = opus_encoder_ctl(encoder, OPUS_SET_VBR(1));
    const int vbr_constraint_result = opus_encoder_ctl(encoder, OPUS_SET_VBR_CONSTRAINT(1));
    // DTX reduces bitrate during silence while retaining 20 ms cadence.
    const int dtx_result = opus_encoder_ctl(encoder, OPUS_SET_DTX(1));
    // A conservative 15% expected-loss hint encourages SILK/LBRR redundancy
    // for links under radio stress. The receiver consumes it only for a
    // single missing audio frame; the configured bitrate target remains fixed.
    const int fec_result = opus_encoder_ctl(encoder, OPUS_SET_INBAND_FEC(1));
    const int packet_loss_result = opus_encoder_ctl(encoder, OPUS_SET_PACKET_LOSS_PERC(15));
    const int max_bandwidth_result =
        opus_encoder_ctl(encoder, OPUS_SET_MAX_BANDWIDTH(OPUS_BANDWIDTH_FULLBAND));
    const int depth_result = opus_encoder_ctl(encoder, OPUS_SET_LSB_DEPTH(16));

    if (bitrate_result != OPUS_OK ||
        complexity_result != OPUS_OK ||
        signal_result != OPUS_OK ||
        vbr_result != OPUS_OK ||
        vbr_constraint_result != OPUS_OK ||
        dtx_result != OPUS_OK ||
        fec_result != OPUS_OK ||
        packet_loss_result != OPUS_OK ||
        max_bandwidth_result != OPUS_OK ||
        depth_result != OPUS_OK) {
        opus_encoder_destroy(encoder);
        return 0;
    }
    auto handle = std::unique_ptr<EncoderHandle>(
        new (std::nothrow) EncoderHandle{encoder, sample_rate, channels});
    if (handle == nullptr) {
        opus_encoder_destroy(encoder);
        return 0;
    }
    return toHandle(handle.release());
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_hamseda_walkie_audio_NativeOpusCodec_nativeCreateDecoder(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jint sample_rate,
    jint channels) {
    if (!isSupportedSampleRate(sample_rate) || !isSupportedChannels(channels)) {
        return 0;
    }
    int error = OPUS_OK;
    OpusDecoder* decoder = opus_decoder_create(sample_rate, channels, &error);
    if (decoder == nullptr || error != OPUS_OK) {
        if (decoder != nullptr) opus_decoder_destroy(decoder);
        return 0;
    }
    auto handle = std::unique_ptr<DecoderHandle>(
        new (std::nothrow) DecoderHandle{decoder, sample_rate, channels});
    if (handle == nullptr) {
        opus_decoder_destroy(decoder);
        return 0;
    }
    return toHandle(handle.release());
}

extern "C" JNIEXPORT jint JNICALL
Java_com_hamseda_walkie_audio_NativeOpusCodec_nativeEncode(
    JNIEnv* env,
    jobject /* thiz */,
    jlong encoder_handle,
    jshortArray pcm_array,
    jint frame_samples,
    jbyteArray output_array) {
    EncoderHandle* handle = fromHandle<EncoderHandle>(encoder_handle);
    if (handle == nullptr || handle->encoder == nullptr ||
        pcm_array == nullptr || output_array == nullptr ||
        !isValidFrameSamples(frame_samples, handle->sample_rate) ||
        // Interleaved PCM: the array must hold frame_samples * channels
        // samples. Division form cannot overflow.
        frame_samples > env->GetArrayLength(pcm_array) / handle->channels ||
        env->GetArrayLength(output_array) <= 0) {
        return OPUS_BAD_ARG;
    }

    jshort* pcm = env->GetShortArrayElements(pcm_array, nullptr);
    if (pcm == nullptr) return OPUS_ALLOC_FAIL;

    jbyte* output = env->GetByteArrayElements(output_array, nullptr);
    if (output == nullptr) {
        env->ReleaseShortArrayElements(pcm_array, pcm, JNI_ABORT);
        return OPUS_ALLOC_FAIL;
    }

    const int encoded_bytes = opus_encode(
        handle->encoder,
        reinterpret_cast<const opus_int16*>(pcm),
        frame_samples,
        reinterpret_cast<unsigned char*>(output),
        env->GetArrayLength(output_array));

    env->ReleaseShortArrayElements(pcm_array, pcm, JNI_ABORT);
    env->ReleaseByteArrayElements(output_array, output, 0);
    return encoded_bytes;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_hamseda_walkie_audio_NativeOpusCodec_nativeSetComplexity(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong encoder_handle,
    jint complexity) {
    EncoderHandle* handle = fromHandle<EncoderHandle>(encoder_handle);
    if (handle == nullptr || handle->encoder == nullptr ||
        complexity < 0 || complexity > 10) {
        return OPUS_BAD_ARG;
    }
    // OPUS_SET_COMPLEXITY is explicitly safe to change during a stream. The
    // Kotlin codec lock serializes this control call with opus_encode().
    return opus_encoder_ctl(handle->encoder, OPUS_SET_COMPLEXITY(complexity));
}

extern "C" JNIEXPORT jint JNICALL
Java_com_hamseda_walkie_audio_NativeOpusCodec_nativeGetComplexity(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong encoder_handle) {
    EncoderHandle* handle = fromHandle<EncoderHandle>(encoder_handle);
    if (handle == nullptr || handle->encoder == nullptr) return OPUS_BAD_ARG;
    opus_int32 complexity = 0;
    const int result = opus_encoder_ctl(handle->encoder, OPUS_GET_COMPLEXITY(&complexity));
    return result == OPUS_OK ? complexity : result;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_hamseda_walkie_audio_NativeOpusCodec_nativeDecode(
    JNIEnv* env,
    jobject /* thiz */,
    jlong decoder_handle,
    jbyteArray packet_array,
    jshortArray output_array,
    jint frame_samples,
    jboolean decode_fec) {
    DecoderHandle* handle = fromHandle<DecoderHandle>(decoder_handle);
    if (handle == nullptr || handle->decoder == nullptr ||
        packet_array == nullptr || output_array == nullptr ||
        !isValidFrameSamples(frame_samples, handle->sample_rate) ||
        // opus_decode writes frame_samples * channels interleaved samples.
        frame_samples > env->GetArrayLength(output_array) / handle->channels ||
        env->GetArrayLength(packet_array) <= 0) {
        return OPUS_BAD_ARG;
    }

    jbyte* packet = env->GetByteArrayElements(packet_array, nullptr);
    if (packet == nullptr) return OPUS_ALLOC_FAIL;

    jshort* output = env->GetShortArrayElements(output_array, nullptr);
    if (output == nullptr) {
        env->ReleaseByteArrayElements(packet_array, packet, JNI_ABORT);
        return OPUS_ALLOC_FAIL;
    }

    const int decoded_samples = opus_decode(
        handle->decoder,
        reinterpret_cast<const unsigned char*>(packet),
        env->GetArrayLength(packet_array),
        reinterpret_cast<opus_int16*>(output),
        frame_samples,
        decode_fec == JNI_TRUE ? 1 : 0);

    env->ReleaseByteArrayElements(packet_array, packet, JNI_ABORT);
    env->ReleaseShortArrayElements(output_array, output, 0);
    return decoded_samples;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_hamseda_walkie_audio_NativeOpusCodec_nativeHasInbandFec(
    JNIEnv* env,
    jobject /* thiz */,
    jbyteArray packet_array) {
    if (packet_array == nullptr) return JNI_FALSE;
    const jsize packet_size = env->GetArrayLength(packet_array);
    if (packet_size <= 0) return JNI_FALSE;

    jbyte* packet = env->GetByteArrayElements(packet_array, nullptr);
    if (packet == nullptr) return JNI_FALSE;
    const int result = opus_packet_has_lbrr(
        reinterpret_cast<const unsigned char*>(packet),
        packet_size);
    env->ReleaseByteArrayElements(packet_array, packet, JNI_ABORT);
    return result == 1 ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_com_hamseda_walkie_audio_NativeOpusCodec_nativeDestroyEncoder(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong encoder_handle) {
    // Ownership contract: the Kotlin owner destroys each non-zero handle
    // exactly once (AtomicLong getAndSet(0) in OpusCodec); 0 is a no-op.
    EncoderHandle* handle = fromHandle<EncoderHandle>(encoder_handle);
    if (handle != nullptr) {
        if (handle->encoder != nullptr) opus_encoder_destroy(handle->encoder);
        delete handle;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_hamseda_walkie_audio_NativeOpusCodec_nativeDestroyDecoder(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong decoder_handle) {
    DecoderHandle* handle = fromHandle<DecoderHandle>(decoder_handle);
    if (handle != nullptr) {
        if (handle->decoder != nullptr) opus_decoder_destroy(handle->decoder);
        delete handle;
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_hamseda_walkie_audio_NativeOpusCodec_nativeVersion(
    JNIEnv* env,
    jobject /* thiz */) {
    const char* version = opus_get_version_string();
    if (version == nullptr) {
        // Kotlin declares a non-null return; hand back an empty string
        // rather than a null that would fail its intrinsic null check.
        // (If even this allocation fails, NewStringUTF returns nullptr
        // with an OutOfMemoryError pending, which is the correct signal.)
        return env->NewStringUTF("");
    }
    return env->NewStringUTF(version);
}
