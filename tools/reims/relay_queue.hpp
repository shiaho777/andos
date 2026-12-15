#pragma once
#include "mirror.h"
#include "ring_readback.hpp"
#include <map>

struct RelayQueue {
    uint64_t id, submit, complete;
    uint32_t txSize, rxSize;
    uint64_t posted = 0, received = 0, completed = 0;
    std::map<uint64_t, uint64_t> pending{};

    static RgfxRingHeader *ring(HkMirror &mirror, uint64_t offset, uint32_t size)
    {
        auto *b = hk_find(&mirror, offset, sizeof(RgfxRingHeader) + uint64_t{size});
        require(b && !(offset & 63) && size >= sizeof(RgfxMsgHeader) && !(size & (size - 1)), "ring bounds");
        return reinterpret_cast<RgfxRingHeader *>(b->live + (offset - b->offset));
    }

    template <typename Fn>
    static void scan(RgfxRingHeader *ring, uint64_t &position, uint32_t size, Fn visit)
    {
        uint64_t end = __atomic_load_n(&ring->producer, __ATOMIC_ACQUIRE);
        require(end - position <= size && !(end & 7), "ring producer");
        while (position != end) {
            size_t offset = position % size;
            auto *record = reinterpret_cast<uint8_t *>(ring + 1) + offset;
            uint32_t type = readValue<uint32_t>(record);
            uint32_t bytes = readValue<uint32_t>(record + 4);
            require(bytes >= 8 && bytes <= size - offset && bytes <= end - position && !(bytes & 7), "ring record");
            if (type != RGFX_MSG_PAD) {
                require(bytes >= sizeof(RgfxMsgHeader), "ring header");
                visit(record, type, bytes);
            }
            position += bytes;
        }
    }

    void finish(HkMirror &mirror, RingReadback *rings = nullptr)
    {
        auto *tx = ring(mirror, submit, txSize);

        scan(tx, posted, txSize, [&](const uint8_t *data, uint32_t type, uint32_t length) {
            if (type == RGFX_CMD_COMMAND_BUFFER_PART) {
                require(length == sizeof(RgfxCommandBufferPart), "command part size");
                auto part = readValue<RgfxCommandBufferPart>(data);
                require(part.queue_obj_id == id, "command part queue");
                if ((part.flags & RGFX_CB_PART_ABORT) || !(part.flags & RGFX_CB_PART_LAST)) return;
                require(pending.emplace(part.cb_obj_id, part.header.seqno).second, "command part identity");
                return;
            }
            uint64_t seqno = readValue<RgfxMsgHeader>(data).seqno;
            if (type == RGFX_CMD_COMMAND_BUFFER_IN_REGION) {
                require(length == sizeof(RgfxCommandBufferInRegion), "command reference size");
                auto ref = readValue<RgfxCommandBufferInRegion>(data);
                auto *block = hk_find(&mirror, ref.region_offset, ref.byte_length);
                require(block && ref.byte_length >= sizeof(RgfxCommandBuffer) && ref.byte_length <= UINT32_MAX &&
                        !((ref.region_offset | ref.byte_length) & 7), "command reference bounds");
                data = block->live + (ref.region_offset - block->offset);
                length = static_cast<uint32_t>(ref.byte_length);
            } else if (type != RGFX_CMD_COMMAND_BUFFER) {
                return;
            }
            require(length >= sizeof(RgfxCommandBuffer), "command buffer size");
            auto cb = readValue<RgfxCommandBuffer>(data);
            require(cb.header.type == RGFX_CMD_COMMAND_BUFFER && cb.header.size == length &&
                    cb.op_bytes == length - sizeof(cb) && cb.queue_obj_id == id &&
                    pending.emplace(cb.cb_obj_id, seqno).second,
                    "queue command identity");
            if (rings) rings->commands(cb.cb_obj_id, data + sizeof(cb), length - sizeof(cb));
        });
        for (unsigned i = 0; i < 6500; ++i) {
            drain(mirror, rings);
            if (__atomic_load_n(&tx->consumer, __ATOMIC_ACQUIRE) == posted &&
                __atomic_load_n(&tx->consumer_idle, __ATOMIC_ACQUIRE) == RGFX_CONSUMER_ASLEEP) {
                if (pending.empty()) return;
                if (i >= 4) {
                    fprintf(stderr, "reims host deferred queue=%llu pending=%zu\n",
                            static_cast<unsigned long long>(id), pending.size());
                    return;
                }
            }
            usleep(1000);
        }
        require(false, "queue progress timeout");
    }

    bool drain(HkMirror &mirror, RingReadback *rings)
    {
        auto *rx = ring(mirror, complete, rxSize);
        uint64_t before = received;
        scan(rx, received, rxSize, [&](const uint8_t *data, uint32_t type, uint32_t length) {
            if (type != RGFX_EVT_CB_COMPLETE) return;
            require(length >= sizeof(RgfxCbComplete), "completion length");
            auto event = readValue<RgfxCbComplete>(data);
            auto entry = pending.find(event.cb_obj_id);
            require(entry != pending.end() && entry->second == event.header.seqno, "completion identity");
            if (rings) rings->complete(mirror, event);
            if (event.status == RGFX_CB_OK) completed = event.header.seqno;
            pending.erase(entry);
            fprintf(stderr, "reims host completed id=%llu seq=%llu status=%u error=%u queue=%llu\n",
                    static_cast<unsigned long long>(event.cb_obj_id),
                    static_cast<unsigned long long>(event.header.seqno), event.status, event.error_code,
                    static_cast<unsigned long long>(id));
        });
        return received != before;
    }

    HkMirrorPublication snapshot(HkMirror &mirror) const
    {
        auto *rx = ring(mirror, complete, rxSize);
        HkMirrorPublication item{complete, {received, completed}};
        memcpy(item.header + 2, reinterpret_cast<const uint8_t *>(rx) + 16, 48);
        return item;
    }
};

struct RelayMemory {
    HkMirror mirror{};
    std::vector<RelayQueue> queues;

    explicit RelayMemory(uint64_t limit) { mirror.limit = limit; }

    ~RelayMemory()
    {
        for (auto &b : mirror.blocks) {
            if (!b.live) continue;
            munmap(b.live, b.size);
            hk_drop(&mirror, &b);
        }
    }

    void release(uint64_t offset)
    {
        auto *b = hk_find(&mirror, offset, 1);
        require(b && b->offset == offset, "free block");
        queues.erase(std::remove_if(queues.begin(), queues.end(), [&](const RelayQueue &q) {
            return hk_find(&mirror, q.submit, 1) == b || hk_find(&mirror, q.complete, 1) == b;
        }), queues.end());
        munmap(b->live, b->size);
        hk_drop(&mirror, b);
    }

    bool collect(RingReadback *rings)
    {
        bool changed = false;
        for (auto &queue : queues) changed |= queue.drain(mirror, rings);
        return changed;
    }

    bool waiting() const
    {
        return std::any_of(queues.begin(), queues.end(), [](const RelayQueue &q) { return !q.pending.empty(); });
    }

    void sendChanges()
    {
        std::vector<HkMirrorPublication> headers;
        for (auto &queue : queues) headers.push_back(queue.snapshot(mirror));
        std::sort(headers.begin(), headers.end(), [](const auto &a, const auto &b) { return a.offset < b.offset; });
        require(hk_send_batch(STDOUT_FILENO, &mirror, headers.data(), headers.size()), "host updates");
    }

    void pollEvent(HkReimsMessage &message)
    {
        auto it = std::find_if(queues.begin(), queues.end(),
                               [&](const RelayQueue &queue) { return queue.id == message.words[0]; });
        require(it != queues.end(), "listen queue");
        auto *rx = RelayQueue::ring(mirror, it->complete, it->rxSize);
        auto *block = hk_find(&mirror, it->complete, sizeof(*rx) + it->rxSize);
        uint64_t posted = __atomic_load_n(&rx->producer, __ATOMIC_ACQUIRE);
        uint64_t previous = it->received;
        require(posted - previous <= it->rxSize && !(posted & 7), "event ring bounds");
        message.words[0] = posted != previous;
        require(hk_transfer(STDOUT_FILENO, &message, sizeof(message), 1), "event poll reply");
        if (posted == previous) return;
        uint64_t start = it->complete - block->offset;
        for (uint64_t pos = previous & ~63ull; pos < posted; pos += 64) {
            require(hk_send_range(STDOUT_FILENO, block, start + sizeof(*rx) + pos % it->rxSize, 64, 0),
                    "event record");
        }
        HkMirrorRange header{it->complete, 64, 1}, end{};
        memcpy(block->sent + start, &posted, sizeof(posted));
        require(hk_transfer(STDOUT_FILENO, &header, sizeof(header), 1) &&
                hk_transfer(STDOUT_FILENO, block->sent + start, 64, 1) &&
                hk_transfer(STDOUT_FILENO, &end, sizeof(end), 1), "event producer");
        it->received = posted;
    }

    void update(Link &link, const linkabi::Request &rq, const linkabi::Reply &rp, RingReadback *rings)
    {
        if (rp.result) return;
        const auto &in = rq.in;
        switch (rq.selector) {
        case kRgfxAccelMethodAlloc: {
            require(rp.map_offset == rp.out[0] && rp.map_size && rp.map_size <= HK_REIMS_MAX_BYTES &&
                    rp.map_size <= mirror.limit && rp.map_offset <= mirror.limit - rp.map_size, "grant range");
            auto *data = static_cast<uint8_t *>(mmap(nullptr, rp.map_size, PROT_READ | PROT_WRITE, MAP_SHARED,
                                                     link.regionFd, rp.map_offset));
            require(data != MAP_FAILED && hk_add(&mirror, rp.map_offset, rp.map_size, data), "map grant");
            fprintf(stderr, "reims host mapped offset=%llu bytes=%llu\n",
                    static_cast<unsigned long long>(rp.map_offset), static_cast<unsigned long long>(rp.map_size));
            break;
        }
        case kRgfxAccelMethodFree:
            release(in[0]);
            break;
        case kRgfxAccelMethodQueueCreate:
            if (rp.out[0] == RGFX_STATUS_OK) {
                require(in[3] <= UINT32_MAX && in[4] <= UINT32_MAX, "queue sizes");
                queues.push_back({in[0], in[1], in[2], static_cast<uint32_t>(in[3]), static_cast<uint32_t>(in[4])});
                queues.back().finish(mirror, rings);
            }
            break;
        case kRgfxAccelMethodQueueDestroy:
            queues.erase(std::remove_if(queues.begin(), queues.end(),
                                        [&](const RelayQueue &q) { return q.id == in[0]; }), queues.end());
            break;
        case kRgfxAccelMethodDoorbell:
            for (auto &queue : queues) {
                if (queue.submit == (in[0] & ~uint64_t{RGFX_DOORBELL_ASKS})) {
                    queue.finish(mirror, rings);
                    return;
                }
            }
            require(false, "unknown queue doorbell");
            break;
        }
    }
};
