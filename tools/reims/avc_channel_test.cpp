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
}
