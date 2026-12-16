#pragma once
#include <media/NdkImageReader.h>
#include <media/NdkMediaCodec.h>
#include <algorithm>
#include <cstdio>
#include <cstring>
#include <memory>
#include <utility>
#include <vector>
#include <unistd.h>
#include "../../xnu/files/bsd/sys/hakios.reims.h"
#include "avc_wire.h"

class AvcDecoder {
    AMediaCodec *codec = nullptr;
    AImageReader *reader = nullptr;
    int width = 0, height = 0;
    bool started = false, draining = false, ended = false;
    std::vector<uint8_t> unit, frame;
    size_t cursor = 0;
    int64_t timestamp = 0;
    unsigned logged = 0;

    bool copy(AImage *image)
    {
        AImageCropRect crop{};
        int32_t format, count;
        if (AImage_getFormat(image, &format) || format != AIMAGE_FORMAT_YUV_420_888 ||
            AImage_getNumberOfPlanes(image, &count) || count != 3 ||
            AImage_getCropRect(image, &crop) || crop.left < 0 || crop.top < 0 ||
            crop.right <= crop.left || crop.bottom <= crop.top || (crop.left & 1) || (crop.top & 1) ||
            crop.right - crop.left != width ||
            crop.bottom - crop.top != height) return false;
        frame.resize(width * height * 3 / 2);
        for (int p = 0; p < 3; ++p) {
            uint8_t *data;
            int length, row, pixel;
            if (AImage_getPlaneData(image, p, &data, &length) || !data || length < 1 ||
                AImage_getPlaneRowStride(image, p, &row) || row < 1 ||
                AImage_getPlanePixelStride(image, p, &pixel) || pixel < 1) return false;
            int step = p ? 2 : 1;
            size_t last = size_t(crop.bottom / step - 1) * row + size_t(crop.right / step - 1) * pixel;
            if (last >= size_t(length)) return false;
            uint8_t *out = frame.data() + (p ? width * height + p - 1 : 0);
            for (int y = 0; y < height / step; ++y) {
                auto *source = data + size_t(y + crop.top / step) * row + size_t(crop.left / step) * pixel;
                for (int x = 0; x < width / step; ++x) out[y * width + x * step] = source[size_t(x) * pixel];
            }
        }
        return true;
    }

public:
    const uint64_t session;
    const char *const prefix;
    const char *const mime;

    AvcDecoder(uint64_t id, bool peer, bool hevc) : session(id),
        prefix(hevc ? (peer ? "reims HEVC peer" : "reims HEVC") : (peer ? "reims AVC peer" : "reims AVC")),
        mime(hevc ? "video/hevc" : "video/avc") {}
    AvcDecoder(const AvcDecoder &) = delete;
    AvcDecoder &operator=(const AvcDecoder &) = delete;

    ~AvcDecoder()
    {
        if (started) AMediaCodec_stop(codec);
        if (codec) AMediaCodec_delete(codec);
        if (reader) AImageReader_delete(reader);
    }

    bool open(int w, int h)
    {
        width = w;
        height = h;
        ANativeWindow *window = nullptr;
        if (AImageReader_new(w, h, AIMAGE_FORMAT_YUV_420_888, 3, &reader) ||
            AImageReader_getWindow(reader, &window)) return false;
        codec = AMediaCodec_createDecoderByType(mime);
        if (!codec) return false;
        AMediaFormat *format = AMediaFormat_new();
        if (!format) return false;
        AMediaFormat_setString(format, AMEDIAFORMAT_KEY_MIME, mime);
        AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_WIDTH, w);
        AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_HEIGHT, h);
        AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_MAX_INPUT_SIZE, HK_AVC_MAX_UNIT);
        auto status = AMediaCodec_configure(codec, format, window, nullptr, 0);
        AMediaFormat_delete(format);
        if (status || AMediaCodec_start(codec)) return false;
        started = true;
        char *name = nullptr;
        if (!AMediaCodec_getName(codec, &name) && name) {
            fprintf(stderr, "%s decoder=%s size=%dx%d\n", prefix, name, width, height);
            AMediaCodec_releaseName(codec, name);
        } else {
            fprintf(stderr, "%s decoder=unknown size=%dx%d\n", prefix, width, height);
        }
        return true;
    }

    HkAvcStatus append(const uint8_t *data, size_t length, uint64_t offset)
    {
        if (draining || !length || offset != unit.size() || length > HK_AVC_MAX_UNIT - unit.size())
            return HkAvcInvalid;
        unit.insert(unit.end(), data, data + length);
        return HkAvcOK;
    }

    HkAvcStatus queue(uint64_t pts, bool drain)
    {
        if (draining || drain != unit.empty() || pts > INT64_MAX) return HkAvcInvalid;
        ssize_t index = AMediaCodec_dequeueInputBuffer(codec, 0);
        if (index == AMEDIACODEC_INFO_TRY_AGAIN_LATER) return HkAvcAgain;
        if (index < 0) return HkAvcFailed;
        size_t size = 0;
        auto *data = AMediaCodec_getInputBuffer(codec, index, &size);
        if (!data || unit.size() > size) return HkAvcFailed;
        if (!drain) memcpy(data, unit.data(), unit.size());
        if (AMediaCodec_queueInputBuffer(codec, index, 0, unit.size(), pts,
                                        drain ? AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM : 0)) return HkAvcFailed;
        unit.clear();
        draining = drain;
        return HkAvcOK;
    }

    HkAvcStatus receive(uint64_t &pts)
    {
        if (!frame.empty()) return HkAvcInvalid;
        if (ended) return HkAvcEnd;
        AMediaCodecBufferInfo info{};
        auto index = AMediaCodec_dequeueOutputBuffer(codec, &info, 5000);
        if (index == AMEDIACODEC_INFO_TRY_AGAIN_LATER || index == AMEDIACODEC_INFO_OUTPUT_FORMAT_CHANGED ||
            index == AMEDIACODEC_INFO_OUTPUT_BUFFERS_CHANGED) return HkAvcAgain;
        if (index < 0) return HkAvcFailed;
        ended = info.flags & AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM;
        bool video = info.size > 0 && !(info.flags & AMEDIACODEC_BUFFER_FLAG_CODEC_CONFIG);
        if (AMediaCodec_releaseOutputBuffer(codec, index, video)) return HkAvcFailed;
        if (!video) return ended ? HkAvcEnd : HkAvcAgain;
        for (unsigned i = 0; i < 500; ++i) {
            AImage *image = nullptr;
            auto status = AImageReader_acquireNextImage(reader, &image);
            if (status == AMEDIA_IMGREADER_NO_BUFFER_AVAILABLE) {
                usleep(1000);
                continue;
            }
            if (status || !image) return HkAvcFailed;
            bool valid = copy(image);
            AImage_delete(image);
            if (!valid || info.presentationTimeUs < 0) return HkAvcFailed;
            timestamp = info.presentationTimeUs;
            pts = timestamp;
            return HkAvcOK;
        }
        return HkAvcFailed;
    }

    HkAvcStatus read(uint64_t offset, uint8_t *data, uint32_t capacity, uint32_t &bytes)
    {
        if (offset != cursor || frame.empty() || !capacity) return HkAvcInvalid;
        bytes = std::min<size_t>(capacity, frame.size() - cursor);
        memcpy(data, frame.data() + cursor, bytes);
        cursor += bytes;
        if (cursor == frame.size()) {
            if (logged < 6) {
                fprintf(stderr, "%s frame pts=%lld bytes=%zu\n", prefix, (long long)timestamp, cursor);
                ++logged;
            }
            frame.clear();
            cursor = 0;
        }
        return HkAvcOK;
    }
};

class AvcChannel {
    std::unique_ptr<AvcDecoder> slots[2];
    uint64_t next = 1;

    HkAvcStatus open(uint64_t width, uint64_t height, uint64_t op, uint64_t &session)
    {
        bool legacy = op == HkAvcOpen;
        if (!hkAvcDimensions(width, height) || next > INT64_MAX) return HkAvcInvalid;
        if ((legacy && (slots[0] || slots[1])) || (slots[0] && !slots[0]->session)) return HkAvcInvalid;
        unsigned index = slots[0] ? 1 : 0;
        if (slots[index]) return HkAvcInvalid;
        auto decoder = std::make_unique<AvcDecoder>(legacy ? 0 : next++, index != 0, op == HkHevcOpenSession);
        if (!decoder->open(int(width), int(height))) return HkAvcFailed;
        session = decoder->session;
        slots[index] = std::move(decoder);
        return HkAvcOK;
    }

    HkAvcStatus dispatch(AvcDecoder &decoder, HkReimsMessage &m, uint32_t length, uint64_t &pts)
    {
        uint64_t a = m.words[2];
        switch (m.words[1]) {
        case HkAvcAppend: return decoder.append(m.data, length, a);
        case HkAvcQueue: return decoder.queue(a, false);
        case HkAvcDrain: return decoder.queue(0, true);
        case HkAvcReceive: return decoder.receive(pts);
        case HkAvcRead: return decoder.read(a, m.data, m.capacity, m.bytes);
        case HkAvcClose:
            fprintf(stderr, "%s closed\n", decoder.prefix);
            return HkAvcOK;
        default: return HkAvcInvalid;
        }
    }

    HkAvcStatus execute(HkReimsMessage &m, uint32_t length, uint64_t &pts)
    {
        uint64_t op = m.words[1], a = m.words[2], b = m.words[3];
        if (m.inputs != 4 || m.outputs != 2 || length > sizeof(m.data) || m.capacity > sizeof(m.data) ||
            (length && op != HkAvcAppend) || (m.capacity && op != HkAvcRead)) return HkAvcInvalid;
        if (op == HkAvcOpen || op == HkAvcOpenSession || op == HkHevcOpenSession)
            return open(a, b, op, pts);
        for (auto &decoder : slots) {
            if (!decoder || decoder->session != b) continue;
            auto result = dispatch(*decoder, m, length, pts);
            if (result == HkAvcFailed || op == HkAvcClose) decoder.reset();
            return result;
        }
        return HkAvcInvalid;
    }

public:
    bool handle(HkReimsMessage &m)
    {
        if (m.selector != kReimsSubmit || !m.inputs || m.words[0] != HK_AVC_MAGIC) return false;
        uint32_t length = m.bytes;
        m.bytes = 0;
        uint64_t pts = 0;
        auto status = execute(m, length, pts);
        m.result = 0;
        m.words[0] = status;
        m.words[1] = pts;
        return true;
    }
};
