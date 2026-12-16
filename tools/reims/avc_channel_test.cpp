#include "avc_host.hpp"
#include "avc_clip.h"
#include <cassert>

int main()
{
    AvcChannel channel;
    HkReimsMessage m{};
    assert(!channel.handle(m));
    m.selector = kReimsSubmit;
    assert(!channel.handle(m));
    auto send = [&](HkAvcOperation op, uint64_t a = 0, uint64_t b = 0, uint32_t bytes = 0, uint32_t capacity = 0) {
        m.inputs = 4;
        m.outputs = 2;
        m.words[0] = HK_AVC_MAGIC;
        m.words[1] = op;
        m.words[2] = a;
        m.words[3] = b;
        m.bytes = bytes;
        m.capacity = capacity;
        assert(channel.handle(m) && !m.result && m.bytes <= capacity);
        return m.words[0];
    };
    assert(send(HkAvcReceive) == HkAvcInvalid);
    assert(send(HkAvcOpen, 0, AvcHeight) == HkAvcInvalid);
    assert(send(HkAvcOpen, 1920, 1920) == HkAvcInvalid);
    assert(send(HkAvcOpen, AvcWidth, AvcHeight) == HkAvcOK);
    assert(send(HkAvcOpen, AvcWidth, AvcHeight) == HkAvcInvalid);
    assert(send(HkAvcQueue) == HkAvcInvalid);
    assert(send(HkAvcAppend, 0, 0, HK_AVC_CHUNK + 1) == HkAvcInvalid);
    assert(send(HkAvcRead, 0, 0, 0, HK_AVC_CHUNK + 1) == HkAvcInvalid);
    assert(send(HkAvcAppend, 1, 0, 1) == HkAvcInvalid);
    AvcUnit clip;
    unsigned length = avcMakeUnit(&clip, 0);
    for (unsigned i = 0; i < length;) {
        unsigned bytes = std::min(length - i, 8191u);
        memcpy(m.data, clip.data + i, bytes);
        assert(send(HkAvcAppend, i, 0, bytes) == HkAvcOK);
        i += bytes;
    }
    assert(send(HkAvcDrain) == HkAvcInvalid);
    assert(send(HkAvcQueue, UINT64_MAX) == HkAvcInvalid);
    auto wait = [&](HkAvcOperation op) {
        for (int i = 0; i < 400; ++i) {
            auto status = send(op, 777);
            if (status != HkAvcAgain) return status;
            usleep(1000);
        }
        return uint64_t(HkAvcFailed);
    };
    assert(wait(HkAvcQueue) == HkAvcOK);
    assert(wait(HkAvcDrain) == HkAvcOK);
    assert(send(HkAvcAppend, 0, 0, 1) == HkAvcInvalid);
    assert(wait(HkAvcReceive) == HkAvcOK && m.words[1] == 777);
    assert(send(HkAvcReceive) == HkAvcInvalid);
    assert(send(HkAvcRead, 1, 0, 0, 64) == HkAvcInvalid);
    assert(send(HkAvcRead) == HkAvcInvalid);
    unsigned total = AvcWidth * AvcHeight * 3 / 2;
    for (unsigned i = 0; i < total;) {
        assert(send(HkAvcRead, i, 0, 0, 4095) == HkAvcOK);
        assert(m.bytes == std::min(total - i, 4095u));
        i += m.bytes;
    }
    assert(send(HkAvcRead, 0, 0, 0, 64) == HkAvcInvalid);
    assert(wait(HkAvcReceive) == HkAvcEnd);
    assert(send(HkAvcClose) == HkAvcOK);
    assert(send(HkAvcClose) == HkAvcInvalid);
    assert(send(HkAvcOpen, AvcWidth, AvcHeight) == HkAvcOK);
    assert(send(HkAvcClose) == HkAvcOK);
    puts("AVC bounds, split access unit, backpressure, end of stream and reopen verified");

    auto open = [&]() {
        assert(send(HkAvcOpenSession, AvcWidth, AvcHeight) == HkAvcOK);
        assert(m.words[1] != 0);
        return m.words[1];
    };
    uint64_t first = open(), peer = open();
    assert(first != peer);
    assert(send(HkAvcOpenSession, AvcWidth, AvcHeight) == HkAvcInvalid);
    assert(send(HkAvcOpen, AvcWidth, AvcHeight) == HkAvcInvalid);
    assert(send(HkAvcClose) == HkAvcInvalid);
    assert(send(HkAvcClose, 0, UINT64_MAX) == HkAvcInvalid);
    AvcUnit alternate = clip;
    auto *block = std::search_n(alternate.data, alternate.data + length, 256, avcValue(0, 0, 0));
    assert(block != alternate.data + length);
    memset(block, 219, 256);
    for (unsigned pos = 0; pos < length;) {
        unsigned bytes = std::min(1003u, length - pos);
        for (auto token : {first, peer}) {
            memcpy(m.data, (token == peer ? alternate : clip).data + pos, bytes);
            assert(send(HkAvcAppend, pos, token, bytes) == HkAvcOK);
        }
        pos += bytes;
    }
    auto complete = [&](HkAvcOperation op, uint64_t token, uint64_t value, HkAvcStatus expected) {
        for (int attempt = 0; attempt < 400; ++attempt) {
            auto status = send(op, value, token);
            if (status == expected) return;
            assert(status == HkAvcAgain);
            usleep(1000);
        }
        assert(false);
    };
    complete(HkAvcQueue, first, 123, HkAvcOK);
    complete(HkAvcQueue, peer, 987, HkAvcOK);
    complete(HkAvcDrain, peer, 0, HkAvcOK);
    complete(HkAvcDrain, first, 0, HkAvcOK);
    complete(HkAvcReceive, peer, 0, HkAvcOK);
    assert(m.words[1] == 987);
    complete(HkAvcReceive, first, 0, HkAvcOK);
    assert(m.words[1] == 123);
    auto read = [&](uint64_t token, unsigned start, unsigned end) {
        for (unsigned pos = start; pos < end;) {
            unsigned count = std::min(1021u, end - pos);
            assert(send(HkAvcRead, pos, token, 0, count) == HkAvcOK && m.bytes == count);
            for (unsigned i = 0; i < count; ++i) {
                unsigned offset = pos + i;
                int p = offset >= AvcWidth * AvcHeight ? 1 + (offset & 1) : 0;
                int x = offset % AvcWidth;
                int y = p ? 2 * (offset / AvcWidth - AvcHeight) : offset / AvcWidth;
                int expected = token == peer && !p && x < 16 && y < 16 ? 219 : avcPixel(0, x, y, p);
                assert(m.data[i] == expected);
            }
            pos += count;
        }
    };
    read(peer, 0, 79);
    read(first, 0, total);
    complete(HkAvcReceive, first, 0, HkAvcEnd);
    assert(send(HkAvcClose, 0, first) == HkAvcOK);
    uint64_t replacement = open();
    assert(replacement != first && replacement != peer);
    assert(send(HkAvcClose, 0, first) == HkAvcInvalid);
    assert(send(HkAvcRead, 79, first, 0, 1) == HkAvcInvalid);
    read(peer, 79, total);
    complete(HkAvcReceive, peer, 0, HkAvcEnd);
    assert(send(HkAvcClose, 0, peer) == HkAvcOK);
    assert(send(HkAvcClose, 0, replacement) == HkAvcOK);
    puts("AVC interleaved sessions, 50688 NV12 bytes, timestamps, stale IDs and independent close verified");
}
