#include <algorithm>
#ifdef NDEBUG
#undef NDEBUG
#endif
#include <cassert>
#include <cstdio>
#include <cstring>
#include <sys/mman.h>
#include <vector>
#include "gpu_link.h"
#include "reims_graphics_wire.h"
#include "RgfxUserClientABI.hpp"

namespace linkabi = idroid::gpulink;
struct Link { int regionFd; };

static void require(bool ok, const char *reason)
{
    if (!ok) throw reason;
}

template <typename T>
static T readValue(const uint8_t *p)
{
    T result;
    memcpy(&result, p, sizeof(result));
    return result;
}

#include "relay_queue.hpp"

int main()
{
    constexpr uint64_t base = HK_REIMS_FIRST_BLOCK;
    alignas(64) uint8_t data[HK_REIMS_PAGE] = {};
    HkMirror mirror{};
    mirror.limit = base + sizeof(data);
    assert(hk_add(&mirror, base, sizeof(data), data));
    RelayQueue q{1, base, base + 1024, 512, 512};
    auto *tx = q.ring(mirror, q.submit, q.txSize);
    auto *rx = q.ring(mirror, q.complete, q.rxSize);
    RgfxCommandBuffer cmd{{RGFX_CMD_COMMAND_BUFFER, sizeof(cmd), 0}, 1, 9, 0};
    RgfxCommandBufferInRegion ref{{RGFX_CMD_COMMAND_BUFFER_IN_REGION, sizeof(ref), 11}, base + 2048, sizeof(cmd)};
    RgfxCommandBufferPart part{{RGFX_CMD_COMMAND_BUFFER_PART, sizeof(part), 12}, 1, 10, 0, 0, base + 3072, 8};
    auto put = [](RgfxRingHeader *ring, auto msg) {
        memcpy(reinterpret_cast<uint8_t *>(ring + 1) + ring->producer, &msg, sizeof(msg));
        ring->producer += sizeof(msg);
    };
    memcpy(data + 2048, &cmd, sizeof(cmd));
    put(tx, ref);
    put(tx, part);
    part.part = 1;
    part.flags = RGFX_CB_PART_LAST;
    part.header.seqno = 13;
    put(tx, part);
    tx->consumer = tx->producer;
    tx->consumer_idle = RGFX_CONSUMER_ASLEEP;
    RgfxCbComplete evt{};
    evt.header = {RGFX_EVT_CB_COMPLETE, sizeof(evt), 11};
    evt.cb_obj_id = 9;
    put(rx, evt);
    evt.cb_obj_id = 10;
    evt.header.seqno = 13;
    put(rx, evt);
    q.finish(mirror);
    auto reject = [&](const char *reason) {
        q.posted = q.received = 0;
        try {
            q.finish(mirror);
        } catch (const char *failure) {
            assert(!strcmp(reason, failure));
            return;
        }
        assert(false);
    };
    ref.header.seqno++;
    memcpy(tx + 1, &ref, sizeof(ref));
    reject("completion identity");
    ref.region_offset = base + sizeof(data) - 8;
    memcpy(tx + 1, &ref, sizeof(ref));
    reject("command reference bounds");
    hk_drop(&mirror, hk_find(&mirror, base, 1));
}
