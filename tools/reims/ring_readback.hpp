#pragma once
#include "widget_capture.h"
#include <map>
#include <string_view>

struct RingCapture {
    FILE *file;
    uint8_t completed = 0;
};

class RingReadback {
    static constexpr uint64_t side = 258;
    static constexpr uint64_t bytes = side * side * 4;
    static constexpr uint32_t bgra8Unorm = 80;
    struct Capture {
        char kind;
        uint64_t offset;
    };
    std::map<uint64_t, char> states, targets;
    std::map<uint64_t, RgfxHeapOverHostMemory> heaps;
    std::map<uint64_t, RgfxBufferAtOffset> buffers;
    std::map<uint64_t, Capture> copies;
    RingCapture &output;

    void capture(uint64_t cb, const RgfxBlitOpCopyTextureToBuffer &copy)
    {
        auto target = targets.find(copy.source_texture_obj_id);
        if (target == targets.end() || !target->second) return;
        require(copy.source_size_width == side && copy.source_size_height == side && copy.source_size_depth == 1 &&
                !copy.source_slice && !copy.source_level && !copy.source_origin_x && !copy.source_origin_y &&
                !copy.source_origin_z && copy.destination_bytes_per_row == side * 4, "ring texture layout");
        auto buffer = buffers.find(copy.destination_buffer_obj_id);
        require(buffer != buffers.end(), "ring readback buffer");
        const auto &b = buffer->second;
        auto heap = heaps.find(b.heap_obj_id);
        require(heap != heaps.end(), "ring readback heap");
        const auto &h = heap->second;
        require(h.region_offset <= UINT64_MAX - h.size_bytes && b.offset <= h.size_bytes &&
                b.length <= h.size_bytes - b.offset && copy.destination_offset <= b.length &&
                bytes <= b.length - copy.destination_offset, "ring readback bounds");
        Capture frame{target->second, h.region_offset + b.offset + copy.destination_offset};
        require(copies.emplace(cb, frame).second, "duplicate ring readback");
        target->second = 0;
    }

public:
    explicit RingReadback(RingCapture &capture) : output(capture) {}

    void submit(const uint8_t *data, uint32_t length)
    {
        if (length < sizeof(RgfxMsgHeader)) return;
        auto type = readValue<RgfxMsgHeader>(data).type;
        if (type == RGFX_CMD_RENDER_PIPELINE_CREATE && length >= sizeof(RgfxRenderPipelineCreate)) {
            auto p = readValue<RgfxRenderPipelineCreate>(data);
            require(p.label_offset <= length && p.label_len <= length - p.label_offset, "pipeline label bounds");
            std::string_view label(reinterpret_cast<const char *>(data + p.label_offset), p.label_len);
            if (label == "ARUIRingsEmptyState") states[p.obj_id] = 'E';
            if (label == "ARUIRingsFillState") states[p.obj_id] = 'F';
        } else if (type == RGFX_CMD_TEXTURE_CREATE && length == sizeof(RgfxTextureCreate)) {
            auto t = readValue<RgfxTextureCreate>(data);
            if (t.desc.width == side && t.desc.height == side && t.desc.pixel_format == bgra8Unorm)
                targets[t.obj_id] = 0;
        } else if (type == RGFX_CMD_HEAP_OVER_HOST_MEMORY && length == sizeof(RgfxHeapOverHostMemory)) {
            auto h = readValue<RgfxHeapOverHostMemory>(data);
            heaps[h.obj_id] = h;
        } else if (type == RGFX_CMD_BUFFER_AT_OFFSET && length == sizeof(RgfxBufferAtOffset)) {
            auto b = readValue<RgfxBufferAtOffset>(data);
            if (b.length >= bytes) buffers[b.obj_id] = b;
        } else if (type == RGFX_CMD_OBJECT_DESTROY && length == sizeof(RgfxObjectDestroy)) {
            auto id = readValue<RgfxObjectDestroy>(data).obj_id;
            states.erase(id);
            targets.erase(id);
            heaps.erase(id);
            buffers.erase(id);
        }
    }

    void commands(uint64_t cb, const uint8_t *data, uint32_t length)
    {
        if (targets.empty() || states.empty()) return;
        uint64_t texture = 0;
        char kind = 0;
        unsigned draws = 0;
        while (length) {
            require(length >= sizeof(RgfxOpHeader), "ring op header");
            auto op = readValue<RgfxOpHeader>(data);
            require(op.len >= sizeof(op) && op.len <= length && !(op.len & 7), "ring op size");
            auto body = data + sizeof(op);
            size_t size = op.len - sizeof(op);
            if (op.tag == RGFX_OP_ENCODER_BEGIN_RENDER) {
                require(size >= sizeof(RgfxRenderPassDesc), "ring render pass");
                if (readValue<RgfxRenderPassDesc>(body).color_count == 1) {
                    require(size >= RGFX_RENDER_PASS_COLOR_OFFSET + sizeof(RgfxRenderPassColorAttachment),
                            "ring color attachment");
                    auto color = readValue<RgfxRenderPassColorAttachment>(body + RGFX_RENDER_PASS_COLOR_OFFSET);
                    auto target = targets.find(color.texture_obj_id);
                    if (target != targets.end()) {
                        texture = target->first;
                        target->second = 0;
                    }
                }
            } else if (op.tag == RGFX_OP_ENCODER_END) {
                texture = 0;
                kind = 0;
                draws = 0;
            } else if (texture && op.tag == RGFX_OP_RENDER_SET_RENDER_PIPELINE_STATE) {
                require(size >= sizeof(RgfxOpSetRenderPipelineState), "ring pipeline binding");
                auto state = states.find(readValue<RgfxOpSetRenderPipelineState>(body).pipeline_obj_id);
                kind = state == states.end() ? 0 : state->second;
                draws = 0;
            } else if (kind && op.tag == RGFX_OP_RENDER_DRAW_INDEXED_PRIMITIVES) {
                require(size >= sizeof(RgfxOpDrawIndexedPrimitives), "ring draw size");
                if (readValue<RgfxOpDrawIndexedPrimitives>(body).index_count == 180 && ++draws == 3)
                    targets[texture] = kind;
            } else if (op.tag == RGFX_OP_BLIT_COPY_TEXTURE_TO_BUFFER) {
                require(size >= sizeof(RgfxBlitOpCopyTextureToBuffer), "ring copy size");
                capture(cb, readValue<RgfxBlitOpCopyTextureToBuffer>(body));
            }
            data += op.len;
            length -= op.len;
        }
    }

    void complete(HkMirror &mirror, const RgfxCbComplete &event)
    {
        auto it = copies.find(event.cb_obj_id);
        if (it == copies.end()) return;
        require(!event.status && !event.error_code, "ring copy failed");
        const auto &frame = it->second;
        auto *block = hk_find(&mirror, frame.offset, bytes);
        require(block, "ring readback mapping");
        const auto *pixels = block->live + (frame.offset - block->offset);
        require(fputc(frame.kind, output.file) != EOF && fwrite(pixels, 1, bytes, output.file) == bytes &&
                !fflush(output.file), "write ring pixels");
        output.completed |= frame.kind == 'E' ? HK_RING_EMPTY : HK_RING_FILL;
        copies.erase(it);
    }
};
