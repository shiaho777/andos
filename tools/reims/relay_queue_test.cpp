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
#include "wire_bytes.hpp"
#include "RgfxUserClientABI.hpp"

namespace linkabi = idroid::gpulink;
struct Link { int regionFd; };

static void require(bool ok, const char *reason)
{
    if (!ok) throw reason;
}

#include "relay_queue.hpp"

static void testRingReadback(RingCapture &capture, bool filled)
{
    constexpr uint32_t size = 258 * 258 * 4;
    constexpr uint64_t base = HK_REIMS_FIRST_BLOCK;
    HkMirror mirror{};
    std::vector<uint8_t> pixels((size + 64 + HK_REIMS_PAGE - 1) & ~(HK_REIMS_PAGE - 1));
    mirror.limit = base + pixels.size();
    assert(hk_add(&mirror, base, pixels.size(), pixels.data()));
    pixels[64] = 123;
    FILE *out = capture.file;
    long before = ftell(out);
    auto previous = capture.completed;
    RingReadback rings(capture);
    auto submit = [&](auto &record, uint32_t type) {
        record.header.type = type;
        rings.submit(reinterpret_cast<const uint8_t *>(&record), sizeof(record));
    };
    RgfxHeapOverHostMemory heap{};
    heap.obj_id = 10;
    heap.region_offset = base;
    heap.size_bytes = pixels.size();
    submit(heap, RGFX_CMD_HEAP_OVER_HOST_MEMORY);
    RgfxBufferAtOffset buffer{};
    buffer.obj_id = 11;
    buffer.heap_obj_id = heap.obj_id;
    buffer.offset = 64;
    buffer.length = size;
    submit(buffer, RGFX_CMD_BUFFER_AT_OFFSET);
    RgfxTextureCreate texture{};
    texture.obj_id = 12;
    texture.desc.width = texture.desc.height = 258;
    texture.desc.pixel_format = 80;
    submit(texture, RGFX_CMD_TEXTURE_CREATE);
    struct Pipeline {
        RgfxRenderPipelineCreate create;
        char label[24];
    } pipeline{};
    strcpy(pipeline.label, filled ? "ARUIRingsFillState" : "ARUIRingsEmptyState");
    pipeline.create.header.type = RGFX_CMD_RENDER_PIPELINE_CREATE;
    pipeline.create.obj_id = 13;
    pipeline.create.label_offset = offsetof(Pipeline, label);
    pipeline.create.label_len = strlen(pipeline.label);
    rings.submit(reinterpret_cast<const uint8_t *>(&pipeline), sizeof(pipeline));
    RgfxRenderPassDesc pass{};
    pass.color_count = 1;
    RgfxRenderPassColorAttachment color{};
    color.texture_obj_id = texture.obj_id;
    Bytes ops;
    encode(ops, RGFX_OP_ENCODER_BEGIN_RENDER, pass, color);
    encode(ops, RGFX_OP_RENDER_SET_RENDER_PIPELINE_STATE, RgfxOpSetRenderPipelineState{pipeline.create.obj_id});
    RgfxOpDrawIndexedPrimitives draw{};
    draw.index_count = 180;
    for (int i = 0; i < 3; ++i) encode(ops, RGFX_OP_RENDER_DRAW_INDEXED_PRIMITIVES, draw);
    encode(ops, RGFX_OP_ENCODER_END);
    rings.commands(1, ops.data(), ops.size());
    RgfxBlitOpCopyTextureToBuffer copy{};
    copy.source_texture_obj_id = texture.obj_id;
    copy.destination_buffer_obj_id = buffer.obj_id;
    copy.source_size_width = copy.source_size_height = 258;
    copy.source_size_depth = 1;
    copy.destination_bytes_per_row = 258 * 4;
    auto readback = [&] {
        ops.clear();
        encode(ops, RGFX_OP_ENCODER_BEGIN_BLIT);
        encode(ops, RGFX_OP_BLIT_COPY_TEXTURE_TO_BUFFER, copy);
        encode(ops, RGFX_OP_ENCODER_END);
        rings.commands(2, ops.data(), ops.size());
    };
    copy.destination_offset = 1;
    try {
        readback();
        assert(false);
    } catch (const char *failure) {
        assert(!strcmp(failure, "ring readback bounds"));
    }
    copy.destination_offset = 0;
    readback();
    RgfxCbComplete event{};
    event.cb_obj_id = 1;
    rings.complete(mirror, event);
    assert(ftell(out) == before && capture.completed == previous);
    event.cb_obj_id = 2;
    event.status = 1;
    try {
        rings.complete(mirror, event);
        assert(false);
    } catch (const char *failure) {
        assert(!strcmp(failure, "ring copy failed"));
    }
    assert(ftell(out) == before && capture.completed == previous);
    event.status = 0;
    rings.complete(mirror, event);
    assert(ftell(out) == before + size + 1);
    assert(!fseek(out, before, SEEK_SET));
    assert(fgetc(out) == (filled ? 'F' : 'E') && fgetc(out) == 123);
    assert(!fseek(out, 0, SEEK_END));
    hk_drop(&mirror, hk_find(&mirror, base, 1));
}

static void testWidgetCapture()
{
    HkReimsMessage message{};
    message.selector = kReimsQueueCreate;
    assert(hk_widget_queue_reply(&message));
    message.selector = kReimsDoorbell;
    assert(hk_widget_queue_reply(&message));
    message.result = -1;
    assert(!hk_widget_queue_reply(&message));
    message.result = 0;
    message.selector = kReimsSubmit;
    assert(!hk_widget_queue_reply(&message));
    assert(!hk_panel_ready(2, false, 0) && hk_panel_ready(3, false, 0));
    for (bool filled : {false, true}) {
        RingCapture capture{tmpfile()};
        assert(capture.file);
        int fds[2];
        assert(!pipe(fds));
        uint8_t progress = 0;
        auto send = [&](uint8_t next) {
            assert(hk_transfer(fds[1], &next, sizeof(next), 1));
            return hk_receive_rings(fds[0], &progress);
        };
        assert(send(0) && !hk_panel_ready(3, true, progress));
        for (int i = 0; i < 2; ++i) {
            testRingReadback(capture, filled);
            assert(send(capture.completed));
            assert(progress == (filled ? HK_RING_FILL : HK_RING_EMPTY));
            assert(!hk_panel_ready(3, true, progress));
        }
        assert(!send(0) && !send(0xff));
        assert(progress == (filled ? HK_RING_FILL : HK_RING_EMPTY));
        testRingReadback(capture, !filled);
        assert(send(capture.completed));
        assert(!hk_panel_ready(2, true, progress) && hk_panel_ready(3, true, progress));
        close(fds[1]);
        assert(!hk_receive_rings(fds[0], &progress));
        close(fds[0]);
        fclose(capture.file);
    }
}

int main()
{
    testWidgetCapture();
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
    q.finish(mirror);
    assert(q.pending.size() == 2 && !q.drain(mirror, nullptr));
    RgfxCbComplete evt{};
    evt.header = {RGFX_EVT_CB_COMPLETE, sizeof(evt), 11};
    evt.cb_obj_id = 9;
    put(rx, evt);
    assert(q.drain(mirror, nullptr) && q.pending.size() == 1);
    auto first = q.snapshot(mirror);
    assert(first.header[0] == sizeof(evt) && first.header[1] == 11);
    evt.cb_obj_id = 10;
    evt.header.seqno = 13;
    put(rx, evt);
    q.finish(mirror);
    assert(q.pending.empty() && q.completed == 13);
    assert(first.header[0] == sizeof(evt) && first.header[1] == 11);
    auto reject = [&](const char *reason) {
        q = RelayQueue{1, base, base + 1024, 512, 512};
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
