#include <algorithm>
#include <atomic>
#include <cerrno>
#include <chrono>
#include <memory>
#include <cstddef>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <initializer_list>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <unistd.h>
#include <vector>
#include "gpu_link.h"
#include "../../xnu/files/bsd/sys/hakios.reims.h"
#include "wire_bytes.hpp"
#include "avc_host.hpp"
#include "RgfxUserClientABI.hpp"

namespace linkabi = idroid::gpulink;
constexpr uint64_t page = 16384;
constexpr uint32_t ringSize = 32768;
constexpr uint32_t rgba8Unorm = 70;
constexpr uint32_t texture2D = 2;
constexpr uint32_t renderTarget = 4;
constexpr uint32_t privateStorage = 32;
constexpr uint32_t rgbaSwizzle = 0x05040302;

static void require(bool ok, const char *reason)
{
    if (!ok) {
        fprintf(stderr, "HakiOS Metal check failed: %s\n", reason);
        exit(1);
    }
}

struct Link {
    int socketFd = -1;
    int regionFd = -1;
    pid_t hostPid = -1;
    uint64_t regionSize = 0;
    uint64_t client = 0, key = 0;
    Bytes answer;
    AvcChannel avc;

    explicit Link(const char *name, bool quiet = false, const Link *attach = nullptr)
    {
        sockaddr_un address{};
        address.sun_family = AF_UNIX;
        size_t length = strlen(name);
        require(length > 1 && length < sizeof(address.sun_path), "socket name");
        memcpy(address.sun_path, name, length);
        if (name[0] == '@') address.sun_path[0] = 0;
        socketFd = socket(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0);
        require(socketFd >= 0, "socket");
        timeval timeout{25, 0};
        for (int opt : {SO_RCVTIMEO, SO_SNDTIMEO})
            require(setsockopt(socketFd, SOL_SOCKET, opt, &timeout, sizeof(timeout)) == 0, "socket timeout");
        require(connect(socketFd, reinterpret_cast<sockaddr *>(&address),
                        offsetof(sockaddr_un, sun_path) + length) == 0, "connect");
        ucred peer{};
        socklen_t size = sizeof(peer);
        require(getsockopt(socketFd, SOL_SOCKET, SO_PEERCRED, &peer, &size) == 0 && peer.uid == getuid(), "host UID");
        hostPid = peer.pid;
        if (attach) {
            linkabi::Request request{};
            request.magic = linkabi::kMagic;
            request.op = linkabi::kAttach;
            request.client = attach->client;
            request.key = attach->key;
            client = attach->client;
            require(!transact(request, {}).result, "attach completion channel");
            timeval forever{};
            require(setsockopt(socketFd, SOL_SOCKET, SO_RCVTIMEO, &forever, sizeof(forever)) == 0,
                    "completion timeout");
            return;
        }
        exchange(linkabi::kHello);
        require(answer.size() == 48 + sizeof(RgfxDeviceInfo) + sizeof(RgfxVideoCaps) &&
                !memcmp(answer.data(), "IGDV", 4) && readValue<uint32_t>(&answer[4]) == RGFX_VERSION &&
                readValue<uint32_t>(&answer[36]) == sizeof(RgfxDeviceInfo) &&
                readValue<uint32_t>(&answer[40]) == sizeof(RgfxVideoCaps) &&
                readValue<uint32_t>(&answer[48]) == RGFX_DEVICE_INFO_VERSION, "wire or device info version");
        regionSize = readValue<uint64_t>(&answer[8]);
        require(regionSize >= RGFX_ALLOCATIONS_OFFSET && regionSize <= (1ull << 32) &&
                !(regionSize & (regionSize - 1)), "device region size");
        auto opened = exchange(linkabi::kOpen);
        client = opened.client;
        key = opened.key;
        struct stat st{};
        require(regionFd >= 0 && fstat(regionFd, &st) == 0 && st.st_size == static_cast<int64_t>(regionSize),
                "device region descriptor");
        auto features = method(kRgfxAccelMethodFeatures, {}, 3);
        require(features.out[2] == kRgfxSelectorMap, "selector map");
        if (!quiet) printf("wire=%u selector_map=%u region=%llu\n", RGFX_VERSION, kRgfxSelectorMap,
               static_cast<unsigned long long>(regionSize));
    }

    Link(const char *name, const Link &device) : Link(name, true)
    {
        struct stat a{}, b{};
        require(!fstat(regionFd, &a) && !fstat(device.regionFd, &b) && a.st_dev == b.st_dev &&
                a.st_ino == b.st_ino && regionSize == device.regionSize, "session region identity");
    }

    void disconnect()
    {
        char byte;
        require(shutdown(socketFd, SHUT_WR) == 0 && recv(socketFd, &byte, 1, 0) == 0, "session close");
    }

    ~Link()
    {
        close(regionFd);
        close(socketFd);
    }

    linkabi::Reply exchange(uint32_t op, uint32_t selector = 0, std::initializer_list<uint64_t> args = {},
                            uint32_t outputs = 0, const Bytes &data = {})
    {
        linkabi::Request request{};
        require(args.size() <= linkabi::kScalars && outputs <= linkabi::kScalars &&
                data.size() <= linkabi::kStructMax, "request bounds");
        request.magic = linkabi::kMagic;
        request.op = op;
        request.selector = selector;
        request.scalars_in = args.size();
        request.scalars_out = outputs;
        request.struct_in_size = data.size();
        request.struct_out_max = linkabi::kStructMax;
        std::copy(args.begin(), args.end(), request.in);
        auto reply = transact(request, data);
        if (reply.result)
            fprintf(stderr, "op=%u selector=%#x IOReturn=%#x\n", op, selector, reply.result);
        require(!reply.result && reply.scalars_out == outputs, "host reply");
        return reply;
    }

    linkabi::Reply transact(const linkabi::Request &request, const Bytes &data)
    {
        Bytes packet;
        append(packet, request);
        packet.insert(packet.end(), data.begin(), data.end());
        auto start = std::chrono::steady_clock::now();
        auto fail = [&](const char *reason, ssize_t bytes, int error = 0) {
            auto elapsed = std::chrono::steady_clock::now() - start;
            fprintf(stderr, "reims rpc failure=%s client=%llu op=%u selector=%#x elapsed_ms=%lld bytes=%zd errno=%d\n",
                    reason, static_cast<unsigned long long>(client), request.op, request.selector,
                    static_cast<long long>(std::chrono::duration_cast<std::chrono::milliseconds>(elapsed).count()),
                    bytes, error);
            exit(1);
        };
        ssize_t sent;
        do {
            sent = send(socketFd, packet.data(), packet.size(), MSG_NOSIGNAL);
        } while (sent < 0 && errno == EINTR);
        if (sent != static_cast<ssize_t>(packet.size()))
            fail(sent < 0 && errno == EAGAIN ? "send_timeout" : "send", sent, sent < 0 ? errno : 0);
        linkabi::Reply reply{};
        answer.resize(linkabi::kStructMax);
        iovec parts[] = {{&reply, sizeof(reply)}, {answer.data(), answer.size()}};
        alignas(cmsghdr) char control[CMSG_SPACE(sizeof(int))]{};
        msghdr message{};
        message.msg_iov = parts;
        message.msg_iovlen = 2;
        message.msg_control = control;
        message.msg_controllen = sizeof(control);
        ssize_t n;
        do {
            n = recvmsg(socketFd, &message, MSG_CMSG_CLOEXEC);
        } while (n < 0 && errno == EINTR);
        if (n < 0) fail(errno == EAGAIN ? "reply_timeout" : "receive", n, errno);
        if (!n) fail("closed", n);
        if (message.msg_flags & (MSG_TRUNC | MSG_CTRUNC)) fail("truncated", n);
        if (n < static_cast<ssize_t>(sizeof(reply)) || sizeof(reply) + reply.struct_out_size != static_cast<size_t>(n))
            fail("length", n);
        auto *header = CMSG_FIRSTHDR(&message);
        if (request.op == linkabi::kOpen) {
            require(header && header->cmsg_level == SOL_SOCKET && header->cmsg_type == SCM_RIGHTS &&
                    header->cmsg_len == CMSG_LEN(sizeof(int)), "open descriptor");
            memcpy(&regionFd, CMSG_DATA(header), sizeof(int));
        } else {
            require(!header, "unexpected descriptor");
        }
        answer.resize(reply.struct_out_size);
        return reply;
    }

    linkabi::Reply method(uint32_t selector, std::initializer_list<uint64_t> args, uint32_t outputs = 0,
                          const Bytes &data = {})
    {
        return exchange(linkabi::kMethod, selector, args, outputs, data);
    }

    template <typename T>
    void submit(uint32_t type, T command, const Bytes &tail = {})
    {
        size_t length = (sizeof(T) + tail.size() + 7) & ~size_t{7};
        require(length <= RGFX_CONTROL_RING_DATA_SIZE / 2, "lifecycle command length");
        command.header = {type, static_cast<uint32_t>(length), 0};
        Bytes data;
        append(data, command);
        data.insert(data.end(), tail.begin(), tail.end());
        data.resize(length);
        method(kRgfxAccelMethodSubmit, {}, 1, data);
    }
};

struct Block {
    Link &link;
    uint64_t offset;
    size_t size;
    uint8_t *data;

    Block(Link &host, size_t bytes) : link(host), size(bytes)
    {
        auto reply = link.method(kRgfxAccelMethodAlloc, {size, page}, 1);
        offset = reply.map_offset;
        require(offset == reply.out[0] && offset >= RGFX_ALLOCATIONS_OFFSET && offset % page == 0 &&
                size == reply.map_size && size <= link.regionSize && offset <= link.regionSize - size,
                "block grant");
        data = static_cast<uint8_t *>(mmap(nullptr, size, PROT_READ | PROT_WRITE, MAP_SHARED, link.regionFd, offset));
        require(data != MAP_FAILED, "map granted block");
    }

    ~Block()
    {
        munmap(data, size);
        link.method(kRgfxAccelMethodFree, {offset});
    }
};

static void loadPipelines(Link &link, uint64_t library, uint64_t pipeline, uint64_t render, const char *path)
{
    FILE *file = fopen(path, "rb");
    require(file, "open metallib");
    Bytes bytes(RGFX_CONTROL_RING_DATA_SIZE / 2);
    size_t length = fread(bytes.data(), 1, bytes.size(), file);
    require(length && feof(file) && !ferror(file), "read metallib");
    fclose(file);
    bytes.resize(length);
    RgfxLibraryCreate lib{};
    lib.obj_id = library;
    lib.byte_length = length;
    link.submit(RGFX_CMD_LIBRARY_CREATE, lib, bytes);
    require(link.answer.size() >= sizeof(RgfxComplete), "library reply");
    auto result = readValue<RgfxComplete>(link.answer.data());
    require(result.header.type == RGFX_EVT_COMPLETE && result.status == RGFX_STATUS_OK, "metallib rejected");
    const char name[] = "hakios_check";
    RgfxComputePipelineCreate create{};
    create.obj_id = pipeline;
    create.function_library_obj_id = library;
    create.name_offset = sizeof(create);
    create.name_len = sizeof(name) - 1;
    create.max_call_stack_depth = 1;
    create.constants_offset = create.stage_input_layouts_offset = create.stage_input_attributes_offset =
        create.linked_offset = sizeof(create) + create.name_len;
    link.submit(RGFX_CMD_COMPUTE_PIPELINE_CREATE, create, Bytes(name, name + create.name_len));
    require(link.answer.size() >= sizeof(RgfxPipelineReflection), "pipeline reply");
    auto reflection = readValue<RgfxPipelineReflection>(link.answer.data());
    require(reflection.header.type == RGFX_EVT_PIPELINE_REFLECTION && reflection.obj_id == pipeline &&
            reflection.kind == RGFX_PIPELINE_KIND_COMPUTE && reflection.status == RGFX_PIPELINE_OK &&
            reflection.max_total_threads_per_threadgroup >= 32, "compute pipeline rejected");
    printf("compiled hakios_check, execution width=%u\n", reflection.thread_execution_width);

    const char vertex[] = "hakios_vertex", fragment[] = "hakios_fragment";
    Bytes names(vertex, vertex + sizeof(vertex) - 1);
    names.insert(names.end(), fragment, fragment + sizeof(fragment) - 1);
    RgfxRenderPipelineCreate draw{};
    draw.obj_id = render;
    draw.vertex_library_obj_id = draw.fragment_library_obj_id = library;
    draw.vertex_name_offset = sizeof(draw);
    draw.vertex_name_len = sizeof(vertex) - 1;
    draw.fragment_name_offset = sizeof(draw) + draw.vertex_name_len;
    draw.fragment_name_len = sizeof(fragment) - 1;
    draw.label_offset = draw.vertex_constants_offset = draw.fragment_constants_offset =
        draw.vertex_layouts_offset = draw.vertex_attributes_offset = draw.vertex_linked_offset =
        draw.fragment_linked_offset = sizeof(draw) + names.size();
    draw.raster_sample_count = draw.color_attachment_count = draw.max_vertex_amplification_count = 1;
    draw.max_vertex_call_stack_depth = draw.max_fragment_call_stack_depth = 1;
    draw.colors[0].pixel_format = rgba8Unorm;
    draw.colors[0].write_mask = 15;
    draw.flags = RGFX_RENDER_PIPELINE_RASTERIZATION_ENABLED;
    link.submit(RGFX_CMD_RENDER_PIPELINE_CREATE, draw, names);
    require(link.answer.size() >= sizeof(RgfxPipelineReflection), "render pipeline reply");
    reflection = readValue<RgfxPipelineReflection>(link.answer.data());
    require(reflection.header.type == RGFX_EVT_PIPELINE_REFLECTION && reflection.obj_id == render &&
            reflection.kind == RGFX_PIPELINE_KIND_RENDER && reflection.status == RGFX_PIPELINE_OK,
            "render pipeline rejected");
    puts("compiled hakios_vertex and hakios_fragment");
}

static uint64_t postCommands(Link &link, Block &submit, Block &complete, uint64_t queue, uint64_t cb, const Bytes &ops)
{
    RgfxCommandBuffer command{};
    command.header = {RGFX_CMD_COMMAND_BUFFER, static_cast<uint32_t>(sizeof(command) + ops.size()), 1};
    command.queue_obj_id = queue;
    command.cb_obj_id = cb;
    command.op_bytes = ops.size();
    require(command.header.size <= ringSize, "command size");
    auto *tx = reinterpret_cast<RgfxRingHeader *>(submit.data);
    auto *rx = reinterpret_cast<RgfxRingHeader *>(complete.data);
    memcpy(submit.data + sizeof(*tx), &command, sizeof(command));
    memcpy(submit.data + sizeof(*tx) + sizeof(command), ops.data(), ops.size());
    __atomic_store_n(&rx->armed, 1, __ATOMIC_RELEASE);
    __atomic_store_n(&tx->producer, command.header.size, __ATOMIC_RELEASE);
    link.method(kRgfxAccelMethodDoorbell, {submit.offset});
    return command.header.seqno;
}

static void execute(Link &link, Block &submit, Block &complete, uint64_t queue, uint64_t cb, const Bytes &ops)
{
    uint64_t seqno = postCommands(link, submit, complete, queue, cb, ops);
    auto *rx = reinterpret_cast<RgfxRingHeader *>(complete.data);
    uint64_t consumed = 0;
    for (unsigned attempt = 0; attempt < 15000; ++attempt) {
        uint64_t produced = __atomic_load_n(&rx->producer, __ATOMIC_ACQUIRE);
        require(produced <= ringSize && produced >= consumed, "completion bounds");
        while (consumed < produced) {
            const auto *data = complete.data + sizeof(*rx) + consumed;
            require(produced - consumed >= sizeof(RgfxMsgHeader), "completion header");
            auto header = readValue<RgfxMsgHeader>(data);
            require(header.size >= sizeof(header) && header.size <= produced - consumed &&
                    header.size % 8 == 0, "completion size");
            consumed += header.size;
            if (header.type == RGFX_EVT_CB_COMPLETE) {
                require(header.size >= sizeof(RgfxCbComplete), "short completion");
                auto event = readValue<RgfxCbComplete>(data);
                require(event.cb_obj_id == cb && header.seqno == seqno &&
                        event.status == RGFX_CB_OK && event.error_code == 0, "command buffer failed");
                __atomic_store_n(&rx->consumer, consumed, __ATOMIC_RELEASE);
                return;
            }
        }
        usleep(1000);
    }
    require(false, "completion timeout");
}

static linkabi::Reply forwardMethod(Link &link, const HkReimsMessage &m, linkabi::Request &request)
{
    require(m.inputs <= linkabi::kScalars && m.outputs <= linkabi::kScalars &&
            m.bytes <= sizeof(m.data) && m.capacity <= sizeof(m.data), "message bounds");
    request.magic = linkabi::kMagic;
    request.op = linkabi::kMethod;
    request.selector = m.selector;
    request.scalars_in = m.inputs;
    request.scalars_out = m.outputs;
    request.struct_in_size = m.bytes;
    request.struct_out_max = m.capacity;
    std::copy_n(m.words, m.inputs, request.in);
    auto reply = link.transact(request, Bytes(m.data, m.data + m.bytes));
    require(reply.scalars_out <= m.outputs && link.answer.size() <= m.capacity &&
            (!reply.map_size || m.selector == kRgfxAccelMethodAlloc), "relay reply");
    return reply;
}

static void copyReply(HkReimsMessage &m, const linkabi::Reply &reply, const Bytes &answer)
{
    m.mapOffset = reply.map_offset;
    m.mapSize = reply.map_size;
    m.result = reply.result;
    m.outputs = reply.scalars_out;
    m.bytes = reply.struct_out_size;
    std::copy_n(reply.out, m.outputs, m.words);
    std::copy(answer.begin(), answer.end(), m.data);
}

static_assert(kReimsEventExport == int(kRgfxSharedEventMethodExport));
static_assert(kReimsEventImport == int(kRgfxSharedEventMethodImport));
static_assert(kReimsTextureExport == int(kRgfxAccelMethodSharedTextureExport));
static_assert(kReimsTextureImport == int(kRgfxAccelMethodSharedTextureImport));
static_assert(sizeof(RgfxTextureDescriptor) == HK_REIMS_TEXTURE_DESC_BYTES);

static void unnameEvent(Link &device, uint64_t name)
{
    require(name != 0, "event name");
    device.exchange(linkabi::kEventUnname, 0, {name});
    fprintf(stderr, "reims event released name=%llu\n", static_cast<unsigned long long>(name));
}

static void releaseName(Link &device, const HkReimsMessage &m)
{
    if (m.selector == kReimsEventUnname) return unnameEvent(device, m.event);
    require(m.selector == kReimsTextureUnname && m.event, "texture name");
    device.method(kReimsTextureUnname, {m.event});
}

static void shareEvent(Link &link, HkReimsMessage &m)
{
    const bool exporting = m.selector == kReimsEventExport;
    require(m.inputs == 3 && m.outputs == (exporting ? 1u : 2u) && !m.bytes && !m.capacity &&
            exporting == !m.event, "event arguments");
    if (exporting) m.event = link.exchange(linkabi::kEventPort, 0, {}, 1).out[0];
    linkabi::Request request{};
    request.magic = linkabi::kMagic;
    request.op = exporting ? linkabi::kEventExport : linkabi::kEventImport;
    request.scalars_in = 4;
    request.scalars_out = m.outputs;
    request.in[0] = m.event;
    std::copy_n(m.words, 3, request.in + 1);
    auto reply = link.transact(request, {});
    require(link.answer.empty() && reply.scalars_out == m.outputs, "event reply");
    copyReply(m, reply, link.answer);
    if (reply.result || reply.out[0] != RGFX_STATUS_OK) {
        if (exporting) unnameEvent(link, m.event);
        fprintf(stderr, "reims event refused result=%#x status=%llu\n", reply.result,
                static_cast<unsigned long long>(reply.out[0]));
        return;
    }
    fprintf(stderr, "reims event %s name=%llu client=%llu value=%llu\n", exporting ? "export" : "import",
            static_cast<unsigned long long>(m.event), static_cast<unsigned long long>(link.client),
            static_cast<unsigned long long>(exporting ? 0 : reply.out[1]));
}

#include "vm_bridge.hpp"
#include "relay_queue.hpp"

struct RelaySession {
    Link link;
    RelayMemory memory;
    std::unique_ptr<RingReadback> rings;
    uint64_t texture = 0;

    RelaySession(const char *socket, const Link &device) : link(socket, device), memory(device.regionSize) {}
};

static int relay(const char *socket, Link &device, FILE *widgets)
{
    HkReimsHello hello{HK_REIMS_MAGIC, HK_REIMS_VERSION, device.regionSize};
    require(fwrite(&hello, sizeof(hello), 1, stdout) == 1, "hello");
    RingCapture capture{widgets};
    std::unique_ptr<RelaySession> sessions[HK_REIMS_SESSIONS];
    HkReimsMessage m{};
    while (hk_transfer(STDIN_FILENO, &m, sizeof(m), 0)) {
        if (m.slot == HK_REIMS_SESSIONS) {
            releaseName(device, m);
            require(hk_transfer(STDOUT_FILENO, &m, sizeof(m), 1), "shared object release");
            continue;
        }
        require(m.slot < HK_REIMS_SESSIONS, "relay slot");
        auto &session = sessions[m.slot];
        if (m.selector == kReimsDisconnect) {
            if (session) {
                session->link.disconnect();
                fprintf(stderr, "reims relay closed slot=%u client=%llu\n", m.slot,
                        static_cast<unsigned long long>(session->link.client));
                session.reset();
            }
            require(hk_transfer(STDOUT_FILENO, &m, sizeof(m), 1), "relay close response");
            continue;
        }
        if (!session) {
            session = std::make_unique<RelaySession>(socket, device);
            if (widgets) session->rings = std::make_unique<RingReadback>(capture);
            fprintf(stderr, "reims relay opened slot=%u client=%llu\n", m.slot,
                    static_cast<unsigned long long>(session->link.client));
        }
        auto &link = session->link;
        auto &memory = session->memory;
        auto &texture = session->texture;
        if (m.selector == kReimsEventExport || m.selector == kReimsEventImport) {
            shareEvent(link, m);
            require(hk_transfer(STDOUT_FILENO, &m, sizeof(m), 1), "event response");
            continue;
        }
        if (m.selector == kReimsEventPoll) {
            if (m.words[0]) {
                memory.pollEvent(m);
            } else {
                m.words[0] = memory.collect(session->rings.get());
                m.words[1] = memory.waiting();
                require(hk_transfer(STDOUT_FILENO, &m, sizeof(m), 1), "completion poll reply");
                if (m.words[0]) memory.sendChanges();
            }
            continue;
        }
        bool sync = false;
        switch (m.selector) {
        case kRgfxAccelMethodFeatures:
        case kRgfxAccelMethodDeviceInfo:
        case kRgfxAccelMethodOpenContext:
        case kRgfxAccelMethodResourceIds:
        case kReimsTextureExport:
        case kReimsTextureImport:
        case kRgfxAccelMethodAlloc:
        case kRgfxAccelMethodFree:
        case kRgfxAccelMethodQueueDestroy:
            break;
        case kRgfxAccelMethodDoorbell:
        case kRgfxAccelMethodQueueCreate:
        case kRgfxAccelMethodSubmit:
            sync = true;
            require(hk_receive_changes(STDIN_FILENO, &memory.mirror), "guest updates");
            break;
        default:
            return 1;
        }
        if (link.avc.handle(m)) {
            memory.collect(session->rings.get());
            m.event = memory.waiting();
            require(hk_transfer(STDOUT_FILENO, &m, sizeof(m), 1), "AVC response");
            memory.sendChanges();
            continue;
        }
        linkabi::Request request{};
        auto reply = forwardMethod(link, m, request);
        memory.update(link, request, reply, session->rings.get());
        fprintf(stderr, "reims relay selector=%#x result=%#x input=%u output=%zu\n",
                m.selector, reply.result, m.bytes, link.answer.size());
        if (!reply.result && m.selector == kRgfxAccelMethodSubmit && m.bytes >= sizeof(RgfxMsgHeader)) {
            if (session->rings) session->rings->submit(m.data, m.bytes);
            uint32_t type = readValue<uint32_t>(m.data);
            if (type == RGFX_CMD_HEAP_TEXTURE_SIZE_AND_ALIGN) {
                require(link.answer.size() == sizeof(RgfxSizeAndAlign), "layout reply length");
                auto layout = readValue<RgfxSizeAndAlign>(link.answer.data());
                require(layout.header.type == RGFX_EVT_SIZE_AND_ALIGN && layout.status == RGFX_STATUS_OK,
                        "layout reply");
                fprintf(stderr, "reims host size=%llu alignment=%llu\n",
                        static_cast<unsigned long long>(layout.size), static_cast<unsigned long long>(layout.align));
            } else if (type == RGFX_CMD_TEXTURE_CREATE && m.bytes == sizeof(RgfxTextureCreate)) {
                auto cmd = readValue<RgfxTextureCreate>(m.data);
                if (cmd.desc.width == 64 && cmd.desc.height == 16 && cmd.desc.pixel_format == rgba8Unorm)
                    texture = cmd.obj_id;
            } else if (type == RGFX_CMD_OBJECT_DESTROY && m.bytes == sizeof(RgfxObjectDestroy) &&
                       texture && readValue<RgfxObjectDestroy>(m.data).obj_id == texture) {
                fprintf(stderr, "reims host texture lifecycle verified\n");
                texture = 0;
            }
        }
        copyReply(m, reply, link.answer);
        if (!m.result && sync) {
            memory.collect(session->rings.get());
            m.event = memory.waiting();
        }
        require(hk_transfer(STDOUT_FILENO, &m, sizeof(m), 1), "relay response");
        if (!m.result && sync) memory.sendChanges();
        if (widgets && hk_widget_queue_reply(&m))
            require(hk_transfer(STDOUT_FILENO, &capture.completed, sizeof(capture.completed), 1), "ring progress");
    }
    return ferror(stdin) ? 1 : 0;
}

static void abandonEvent(Link &link, Block &submit, Block &complete, uint64_t base)
{
    const uint64_t queue = base + 1, buffer = base + 2, event = base + 3;
    link.submit(RGFX_CMD_SHARED_EVENT_CREATE, RgfxSharedEventCreate{{}, event, 7});
    uint64_t name = link.exchange(linkabi::kEventPort, 0, {}, 1).out[0];
    auto exported = link.exchange(linkabi::kEventExport, 0, {name, base >> RGFX_CONTEXT_OBJ_ID_SHIFT, event, queue}, 1);
    require(name && exported.out[0] == RGFX_STATUS_OK, "export shared event");
    Bytes ops;
    encode(ops, RGFX_OP_WAIT_EVENT, RgfxOpEvent{event, 19});
    encode(ops, RGFX_OP_ENCODER_BEGIN_BLIT);
    RgfxBlitOpFillBuffer fill{};
    fill.buffer_obj_id = buffer;
    fill.range_length = 4096;
    fill.value = 0x45;
    encode(ops, RGFX_OP_BLIT_FILL_BUFFER, fill);
    encode(ops, RGFX_OP_ENCODER_END);
    postCommands(link, submit, complete, queue, base + 4, ops);
    auto *tx = reinterpret_cast<RgfxRingHeader *>(submit.data);
    auto *rx = reinterpret_cast<RgfxRingHeader *>(complete.data);
    for (unsigned i = 0; i < 2000 && __atomic_load_n(&tx->consumer, __ATOMIC_ACQUIRE) != tx->producer; ++i)
        usleep(1000);
    require(__atomic_load_n(&tx->consumer, __ATOMIC_ACQUIRE) == tx->producer, "event wait not consumed");
    usleep(100000);
    require(!__atomic_load_n(&rx->producer, __ATOMIC_ACQUIRE), "event wait completed early");
    auto features = link.method(kRgfxAccelMethodFeatures, {}, 4);
    require(features.out[2] == kRgfxSelectorMap && !features.out[3], "event wait counted as pending GPU work");
    link.disconnect();
    printf("reims: abandoned event name=%llu client=%llu waiting for 19 at 7\n",
           static_cast<unsigned long long>(name), static_cast<unsigned long long>(link.client));
    _exit(0);
}

int main(int argc, char **argv)
{
    require(argc == 3, "usage: host-check socket check.metallib");
    setvbuf(stdout, nullptr, _IONBF, 0);
    if (!strcmp(argv[2], "--vm")) return runVm(argv[1]);
    bool widgets = !strcmp(argv[2], "--relay-widgets");
    bool bridge = widgets || !strcmp(argv[2], "--relay");
    Link link(argv[1], bridge);
    if (bridge) {
        FILE *output = widgets ? fopen("rings.bgra", "wbx") : nullptr;
        require(!widgets || output, "open ring capture");
        int result = relay(argv[1], link, output);
        if (output) require(!fclose(output), "close ring capture");
        return result;
    }
    auto context = link.method(kRgfxAccelMethodOpenContext, {}, 6);
    const uint64_t base = context.out[1];
    require(base && base == context.out[0] << RGFX_CONTEXT_OBJ_ID_SHIFT && context.out[4] == link.regionSize,
            "context");
    const uint64_t queue = base + 1, buffer = base + 2, library = base + 3, pipeline = base + 4;
    Block submit(link, 3 * page), complete(link, 3 * page), shared(link, page);
    auto created = link.method(kRgfxAccelMethodQueueCreate,
        {queue, submit.offset, complete.offset, ringSize, ringSize, 0}, 1);
    require(created.out[0] == RGFX_STATUS_OK, "create queue");
    memset(shared.data, 0x5a, shared.size);
    RgfxBufferOverHostMemory memory{};
    memory.obj_id = buffer;
    memory.gpu_address = context.out[2];
    memory.region_offset = shared.offset;
    memory.length = shared.size;
    link.submit(RGFX_CMD_BUFFER_OVER_HOST_MEMORY, memory);
    if (!strcmp(argv[2], "--abandon-event")) abandonEvent(link, submit, complete, base);
    const uint64_t render = base + 6, texture = base + 7;
    loadPipelines(link, library, pipeline, render, argv[2]);
    RgfxTextureCreate target{};
    target.obj_id = texture;
    target.gpu_address = context.out[2] + page;
    target.resource_id = link.method(kRgfxAccelMethodResourceIds, {}, 2).out[0];
    target.desc = {rgba8Unorm, texture2D, 64, 16, 1, 1, 1, 1, renderTarget, privateStorage, rgbaSwizzle, 0};
    link.submit(RGFX_CMD_TEXTURE_CREATE, target);
    Bytes ops;
    encode(ops, RGFX_OP_ENCODER_BEGIN_BLIT);
    RgfxBlitOpFillBuffer fill{};
    fill.buffer_obj_id = buffer;
    fill.range_length = 4096;
    fill.value = 0xa7;
    encode(ops, RGFX_OP_BLIT_FILL_BUFFER, fill);
    encode(ops, RGFX_OP_ENCODER_END);
    encode(ops, RGFX_OP_ENCODER_BEGIN_COMPUTE, RgfxComputePassDesc{});
    encode(ops, RGFX_OP_COMPUTE_SET_COMPUTE_PIPELINE_STATE, RgfxComputeOpSetComputePipelineState{pipeline});
    encode(ops, RGFX_OP_COMPUTE_SET_BUFFERS, RgfxComputeOpSetBuffers{0, 1}, RgfxComputeBufferBinding{buffer, 0});
    encode(ops, RGFX_OP_COMPUTE_DISPATCH_THREADGROUPS, RgfxComputeOpDispatchThreadgroups{32, 1, 1, 32, 1, 1});
    encode(ops, RGFX_OP_ENCODER_END);
    RgfxRenderPassDesc pass{};
    pass.color_count = 1;
    RgfxRenderPassColorAttachment color{};
    color.texture_obj_id = texture;
    color.load_action = 2;
    color.store_action = 1;
    encode(ops, RGFX_OP_ENCODER_BEGIN_RENDER, pass, color);
    encode(ops, RGFX_OP_RENDER_SET_RENDER_PIPELINE_STATE, RgfxOpSetRenderPipelineState{render});
    encode(ops, RGFX_OP_RENDER_DRAW_PRIMITIVES, RgfxOpDrawPrimitives{3, 0, 3});
    encode(ops, RGFX_OP_ENCODER_END);
    encode(ops, RGFX_OP_ENCODER_BEGIN_BLIT);
    RgfxBlitOpCopyTextureToBuffer copy{};
    copy.source_texture_obj_id = texture;
    copy.destination_buffer_obj_id = buffer;
    copy.source_size_width = 64;
    copy.source_size_height = 16;
    copy.source_size_depth = 1;
    copy.destination_offset = 4096;
    copy.destination_bytes_per_row = 256;
    copy.destination_bytes_per_image = 4096;
    encode(ops, RGFX_OP_BLIT_COPY_TEXTURE_TO_BUFFER, copy);
    encode(ops, RGFX_OP_ENCODER_END);
    execute(link, submit, complete, queue, base + 5, ops);
    for (uint32_t i = 0; i < shared.size / 4; i++) {
        uint32_t expected = 0x5a5a5a5au;
        if (i < 1024) expected = (0xa7a7a7a7u ^ (i * 0x9e3779b9u)) + 0x484b4750u;
        else if (i < 2048) expected = (i % 64 < 32) ? 0xff0000ffu : 0xff00ff00u;
        uint32_t value = readValue<uint32_t>(shared.data + i * 4);
        if (value != expected) {
            fprintf(stderr, "word %u: expected %08x got %08x\n", i, expected, value);
            exit(1);
        }
    }
    link.method(kRgfxAccelMethodQueueDestroy, {queue});
    for (uint64_t object : {texture, render, pipeline, library, buffer})
        link.submit(RGFX_CMD_OBJECT_DESTROY, RgfxObjectDestroy{{}, object});
    puts("HakiOS Metal: 1024 compute results, 1024 pixels and 2048 guard words verified");
    return 0;
}
