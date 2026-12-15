#include <jni.h>

#include <android/native_window.h>
#include <android/native_window_jni.h>

#include <algorithm>
#include <cstdint>
#include <limits>
#include <new>

extern "C" {
#include <libavcodec/avcodec.h>
#include <libavutil/error.h>
#include <libavutil/imgutils.h>
#include <libavutil/mem.h>
#include <libavutil/pixfmt.h>
#include <libswscale/swscale.h>
}

namespace {

constexpr jint kTryAgain = 1;
constexpr jint kEndOfStream = 2;
constexpr int kTimeBase = 1000000;

struct Decoder {
    AVCodecContext* codec = nullptr;
    AVFrame* frame = nullptr;
    AVPacket* packet = nullptr;
    SwsContext* toYuv420 = nullptr;
    bool hasFrame = false;
    bool eosSent = false;
    int64_t lastSubmittedPtsUs = AV_NOPTS_VALUE;
};

// Owned only by the Media3 renderer thread. Never retain a Java Surface or a
// window reference across seeks, backgrounding or display replacement.
struct SurfaceConverter {
    SwsContext* rgba = nullptr;
    int width = 0;
    int height = 0;
    int outWidth = 0;
    int outHeight = 0;
    int colorSpace = 0;

    ~SurfaceConverter() { sws_freeContext(rgba); }

    SwsContext* forFrame(int w, int h, const ANativeWindow_Buffer& out, int color) {
        if (rgba != nullptr && width == w && height == h && outWidth == out.width &&
                outHeight == out.height && colorSpace == color) return rgba;
        rgba = sws_getCachedContext(rgba, w, h, AV_PIX_FMT_YUV420P,
                                    out.width, out.height, AV_PIX_FMT_RGBA,
                                    SWS_BILINEAR, nullptr, nullptr, nullptr);
        if (rgba == nullptr) return nullptr;
        width = w;
        height = h;
        outWidth = out.width;
        outHeight = out.height;
        colorSpace = color;
        const int* coefficients = sws_getCoefficients(color);
        (void)sws_setColorspaceDetails(rgba, coefficients, 0, coefficients, 1,
                                      0, 1 << 16, 1 << 16);
        return rgba;
    }
};

Decoder* fromHandle(jlong handle) {
    return reinterpret_cast<Decoder*>(static_cast<intptr_t>(handle));
}

jint sendResult(int result) {
    if (result == AVERROR(EAGAIN)) return kTryAgain;
    if (result == AVERROR_EOF) return kEndOfStream;
    return result < 0 ? result : 0;
}

bool directBuffer(JNIEnv* env, jobject buffer, uint8_t** address, jlong* capacity) {
    if (buffer == nullptr) return false;
    void* directAddress = env->GetDirectBufferAddress(buffer);
    const jlong directCapacity = env->GetDirectBufferCapacity(buffer);
    if (directAddress == nullptr || directCapacity < 0) return false;
    *address = static_cast<uint8_t*>(directAddress);
    *capacity = directCapacity;
    return true;
}

int swsColorSpace(int colorSpace) {
    // androidx.media3.common.C constants: BT709=1, BT601=2, BT2020=6.
    switch (colorSpace) {
        case 2: return SWS_CS_ITU601;
        case 6: return SWS_CS_BT2020;
        default: return SWS_CS_ITU709;
    }
}

void destroy(Decoder* decoder) {
    if (decoder == nullptr) return;
    sws_freeContext(decoder->toYuv420);
    av_packet_free(&decoder->packet);
    av_frame_free(&decoder->frame);
    avcodec_free_context(&decoder->codec);
    delete decoder;
}

}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_com_hongguo_watch_player_ByteVc2Native_create(
        JNIEnv* env, jclass, jbyteArray extraData, jint threads) {
    const AVCodec* implementation = avcodec_find_decoder(AV_CODEC_ID_BVC2);
    if (implementation == nullptr) return 0;

    Decoder* decoder = new (std::nothrow) Decoder();
    if (decoder == nullptr) return 0;
    decoder->codec = avcodec_alloc_context3(implementation);
    decoder->frame = av_frame_alloc();
    decoder->packet = av_packet_alloc();
    if (decoder->codec == nullptr || decoder->frame == nullptr || decoder->packet == nullptr) {
        destroy(decoder);
        return 0;
    }

    // Limit allocation even when a stream is mislabeled. Include coded-frame padding.
    decoder->codec->max_pixels = sizeof(void*) == 4 ? 1024 * 640 : 1536 * 832;
    decoder->codec->pkt_timebase = AVRational{1, kTimeBase};
    decoder->codec->time_base = AVRational{1, kTimeBase};
    decoder->codec->thread_count = std::clamp(static_cast<int>(threads), 1, 4);
    decoder->codec->thread_type = FF_THREAD_FRAME | FF_THREAD_SLICE;
    if (extraData != nullptr) {
        const jsize length = env->GetArrayLength(extraData);
        if (length > 0) {
            decoder->codec->extradata = static_cast<uint8_t*>(
                    av_mallocz(static_cast<size_t>(length) + AV_INPUT_BUFFER_PADDING_SIZE));
            if (decoder->codec->extradata == nullptr) {
                destroy(decoder);
                return 0;
            }
            env->GetByteArrayRegion(
                    extraData, 0, length,
                    reinterpret_cast<jbyte*>(decoder->codec->extradata));
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
                destroy(decoder);
                return 0;
            }
            decoder->codec->extradata_size = length;
        }
    }

    if (avcodec_open2(decoder->codec, implementation, nullptr) < 0) {
        destroy(decoder);
        return 0;
    }
    return static_cast<jlong>(reinterpret_cast<intptr_t>(decoder));
}

extern "C" JNIEXPORT jint JNICALL
Java_com_hongguo_watch_player_ByteVc2Native_decode(
        JNIEnv* env, jclass, jlong handle, jobject input,
        jint offset, jint size, jlong presentationTimeUs) {
    Decoder* decoder = fromHandle(handle);
    if (decoder == nullptr || decoder->codec == nullptr || decoder->eosSent) return AVERROR(EINVAL);
    if (decoder->hasFrame) return kTryAgain;
    if (input == nullptr || offset < 0 || size <= 0) return AVERROR(EINVAL);

    uint8_t* address = nullptr;
    jlong capacity = 0;
    if (!directBuffer(env, input, &address, &capacity)
            || static_cast<jlong>(offset) + size > capacity) return AVERROR(EINVAL);

    AVPacket* packet = decoder->packet;
    int result = av_new_packet(packet, size);
    if (result >= 0) {
        std::copy(address + offset, address + offset + size, packet->data);
        packet->pts = presentationTimeUs;
        packet->dts = presentationTimeUs;
        decoder->lastSubmittedPtsUs = presentationTimeUs;
        result = avcodec_send_packet(decoder->codec, packet);
    }
    av_packet_unref(packet);
    return sendResult(result);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_hongguo_watch_player_ByteVc2Native_signalEos(
        JNIEnv*, jclass, jlong handle) {
    Decoder* decoder = fromHandle(handle);
    if (decoder == nullptr || decoder->codec == nullptr) return AVERROR(EINVAL);
    if (decoder->hasFrame) return kTryAgain;
    const int result = avcodec_send_packet(decoder->codec, nullptr);
    if (result >= 0 || result == AVERROR_EOF) decoder->eosSent = true;
    return sendResult(result);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_hongguo_watch_player_ByteVc2Native_receive(
        JNIEnv*, jclass, jlong handle) {
    Decoder* decoder = fromHandle(handle);
    if (decoder == nullptr || decoder->codec == nullptr) return AVERROR(EINVAL);
    if (decoder->hasFrame) return 0;
    av_frame_unref(decoder->frame);
    const int result = avcodec_receive_frame(decoder->codec, decoder->frame);
    if (result == AVERROR(EAGAIN)) return kTryAgain;
    if (result == AVERROR_EOF) return kEndOfStream;
    if (result < 0) return result;
    decoder->hasFrame = true;
    return 0;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_hongguo_watch_player_ByteVc2Native_frameWidth(
        JNIEnv*, jclass, jlong handle) {
    Decoder* decoder = fromHandle(handle);
    return decoder != nullptr && decoder->hasFrame ? decoder->frame->width : 0;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_hongguo_watch_player_ByteVc2Native_frameHeight(
        JNIEnv*, jclass, jlong handle) {
    Decoder* decoder = fromHandle(handle);
    return decoder != nullptr && decoder->hasFrame ? decoder->frame->height : 0;
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_hongguo_watch_player_ByteVc2Native_frameTimeUs(
        JNIEnv*, jclass, jlong handle) {
    Decoder* decoder = fromHandle(handle);
    if (decoder == nullptr || !decoder->hasFrame) return AV_NOPTS_VALUE;
    const int64_t timestamp = decoder->frame->best_effort_timestamp != AV_NOPTS_VALUE
            ? decoder->frame->best_effort_timestamp
            : decoder->frame->pts != AV_NOPTS_VALUE
                    ? decoder->frame->pts
                    : decoder->lastSubmittedPtsUs;
    return timestamp == AV_NOPTS_VALUE
            ? 0
            : av_rescale_q(timestamp, decoder->codec->pkt_timebase, AVRational{1, kTimeBase});
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_hongguo_watch_player_ByteVc2Native_copyYuv(
        JNIEnv* env, jclass, jlong handle,
        jobject yBuffer, jobject uBuffer, jobject vBuffer,
        jint yStride, jint uvStride) {
    Decoder* decoder = fromHandle(handle);
    if (decoder == nullptr || !decoder->hasFrame) return JNI_FALSE;
    const int width = decoder->frame->width;
    const int height = decoder->frame->height;
    if (width <= 0 || height <= 0 || yStride < width || uvStride < (width + 1) / 2) return JNI_FALSE;

    uint8_t* y = nullptr;
    uint8_t* u = nullptr;
    uint8_t* v = nullptr;
    jlong yCapacity = 0;
    jlong uCapacity = 0;
    jlong vCapacity = 0;
    if (!directBuffer(env, yBuffer, &y, &yCapacity)
            || !directBuffer(env, uBuffer, &u, &uCapacity)
            || !directBuffer(env, vBuffer, &v, &vCapacity)) return JNI_FALSE;
    const jlong yNeeded = static_cast<jlong>(yStride) * height;
    const jlong uvNeeded = static_cast<jlong>(uvStride) * ((height + 1) / 2);
    if (yCapacity < yNeeded || uCapacity < uvNeeded || vCapacity < uvNeeded) return JNI_FALSE;

    uint8_t* outputData[4] = {y, u, v, nullptr};
    const int outputLinesize[4] = {yStride, uvStride, uvStride, 0};
    const AVPixelFormat outputFormat = AV_PIX_FMT_YUV420P;
    if (decoder->frame->format == outputFormat) {
        av_image_copy(outputData, outputLinesize, decoder->frame->data, decoder->frame->linesize,
                      outputFormat, width, height);
        decoder->hasFrame = false;
        return JNI_TRUE;
    }
    decoder->toYuv420 = sws_getCachedContext(
            decoder->toYuv420,
            width, height, static_cast<AVPixelFormat>(decoder->frame->format),
            width, height, outputFormat, SWS_BILINEAR,
            nullptr, nullptr, nullptr);
    if (decoder->toYuv420 == nullptr) return JNI_FALSE;

    const int rows = sws_scale(
            decoder->toYuv420,
            decoder->frame->data, decoder->frame->linesize,
            0, height, outputData, outputLinesize);
    if (rows != height) return JNI_FALSE;

    decoder->hasFrame = false;
    return JNI_TRUE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_hongguo_watch_player_ByteVc2Native_discardFrame(
        JNIEnv*, jclass, jlong handle) {
    Decoder* decoder = fromHandle(handle);
    if (decoder == nullptr || !decoder->hasFrame) return JNI_FALSE;
    av_frame_unref(decoder->frame);
    decoder->hasFrame = false;
    return JNI_TRUE;
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_hongguo_watch_player_ByteVc2Native_createSurfaceConverter(JNIEnv*, jclass) {
    auto* converter = new (std::nothrow) SurfaceConverter();
    return static_cast<jlong>(reinterpret_cast<intptr_t>(converter));
}

extern "C" JNIEXPORT void JNICALL
Java_com_hongguo_watch_player_ByteVc2Native_releaseSurfaceConverter(JNIEnv*, jclass, jlong handle) {
    delete reinterpret_cast<SurfaceConverter*>(static_cast<intptr_t>(handle));
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_hongguo_watch_player_ByteVc2Native_renderYuvToSurface(
        JNIEnv* env, jclass, jlong handle, jobject surface,
        jobject yBuffer, jobject uBuffer, jobject vBuffer,
        jint yStride, jint uvStride, jint width, jint height, jint colorSpace) {
    auto* converter = reinterpret_cast<SurfaceConverter*>(static_cast<intptr_t>(handle));
    if (converter == nullptr || surface == nullptr || width <= 0 || height <= 0
            || yStride < width || uvStride < (width + 1) / 2) return JNI_FALSE;

    uint8_t* y = nullptr;
    uint8_t* u = nullptr;
    uint8_t* v = nullptr;
    jlong yCapacity = 0;
    jlong uCapacity = 0;
    jlong vCapacity = 0;
    if (!directBuffer(env, yBuffer, &y, &yCapacity)
            || !directBuffer(env, uBuffer, &u, &uCapacity)
            || !directBuffer(env, vBuffer, &v, &vCapacity)) return JNI_FALSE;
    const jlong yNeeded = static_cast<jlong>(yStride) * height;
    const jlong uvNeeded = static_cast<jlong>(uvStride) * ((height + 1) / 2);
    if (yCapacity < yNeeded || uCapacity < uvNeeded || vCapacity < uvNeeded) return JNI_FALSE;

    ANativeWindow* window = ANativeWindow_fromSurface(env, surface);
    if (window == nullptr) return JNI_FALSE;
    const bool geometryChanged = ANativeWindow_getWidth(window) != width ||
            ANativeWindow_getHeight(window) != height ||
            ANativeWindow_getFormat(window) != WINDOW_FORMAT_RGBA_8888;
    if (geometryChanged &&
            ANativeWindow_setBuffersGeometry(window, width, height, WINDOW_FORMAT_RGBA_8888) != 0) {
        ANativeWindow_release(window);
        return JNI_FALSE;
    }

    ANativeWindow_Buffer buffer{};
    if (ANativeWindow_lock(window, &buffer, nullptr) != 0) {
        ANativeWindow_release(window);
        return JNI_FALSE;
    }
    if (buffer.bits == nullptr || buffer.width <= 0 || buffer.height <= 0
            || buffer.stride < buffer.width || buffer.format != WINDOW_FORMAT_RGBA_8888) {
        (void)ANativeWindow_unlockAndPost(window);
        ANativeWindow_release(window);
        return JNI_FALSE;
    }

    const int outputLinesize[4] = {buffer.stride * 4, 0, 0, 0};
    uint8_t* outputData[4] = {static_cast<uint8_t*>(buffer.bits), nullptr, nullptr, nullptr};
    SwsContext* scaler = converter->forFrame(width, height, buffer, swsColorSpace(colorSpace));
    bool success = false;
    if (scaler != nullptr) {
        const uint8_t* inputData[4] = {y, u, v, nullptr};
        const int inputLinesize[4] = {yStride, uvStride, uvStride, 0};
        success = sws_scale(scaler, inputData, inputLinesize, 0, height,
                            outputData, outputLinesize) == buffer.height;
    }
    const int postResult = ANativeWindow_unlockAndPost(window);
    ANativeWindow_release(window);
    return success && postResult == 0 ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_com_hongguo_watch_player_ByteVc2Native_flush(
        JNIEnv*, jclass, jlong handle) {
    Decoder* decoder = fromHandle(handle);
    if (decoder == nullptr || decoder->codec == nullptr) return;
    av_frame_unref(decoder->frame);
    avcodec_flush_buffers(decoder->codec);
    decoder->hasFrame = false;
    decoder->eosSent = false;
    decoder->lastSubmittedPtsUs = AV_NOPTS_VALUE;
}

extern "C" JNIEXPORT void JNICALL
Java_com_hongguo_watch_player_ByteVc2Native_release(
        JNIEnv*, jclass, jlong handle) {
    destroy(fromHandle(handle));
}
