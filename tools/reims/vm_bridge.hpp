#pragma once
#include <fcntl.h>
#include <thread>
#include "vm_pause.hpp"

static_assert(sizeof(HkReimsControl) <= HK_REIMS_SIZE && HK_REIMS_SIZE <= HK_REIMS_NATIVE_SIZE);
static_assert(HK_REIMS_FIRST_BLOCK == RGFX_ALLOCATIONS_OFFSET);

struct VmSession {
    Link link;
    Link events;
    HkReimsMailbox &box;
    std::atomic<bool> closing{false};
    std::thread worker;

    VmSession(const char *socket, const Link &device, HkReimsMailbox &mailbox)
        : link(socket, device), events(socket, true, &link), box(mailbox), worker([this] { listen(); }) {}

    void listen()
    {
        linkabi::Request request{};
        request.magic = linkabi::kMagic;
        request.op = linkabi::kMethod;
        request.selector = kRgfxAccelMethodWaitCompletions;
        request.scalars_in = request.scalars_out = 1;
        while (!closing) {
            auto reply = events.transact(request, {});
            if (closing) break;
            require(!reply.result && reply.scalars_out == 1, "session completions");
            request.in[0] = reply.out[0];
            __atomic_store_n(&box.wakes, reply.out[0], __ATOMIC_RELEASE);
            if (reply.out[0] <= 8) fprintf(stderr, "reims vm wake=%llu client=%llu\n",
                static_cast<unsigned long long>(reply.out[0]), static_cast<unsigned long long>(link.client));
        }
    }

    ~VmSession()
    {
        closing = true;
        link.disconnect();
        worker.join();
        __atomic_store_n(&box.wakes, 0, __ATOMIC_RELEASE);
    }
};

static void serveVm(Link &link, HkReimsMessage &message)
{
    switch (message.selector) {
    case kReimsEventExport:
    case kReimsEventImport:
        return shareEvent(link, message);
    case kRgfxAccelMethodFeatures:
    case kRgfxAccelMethodDeviceInfo:
    case kRgfxAccelMethodOpenContext:
    case kRgfxAccelMethodResourceIds:
    case kReimsTextureExport:
    case kReimsTextureImport:
    case kRgfxAccelMethodAlloc:
    case kRgfxAccelMethodFree:
    case kRgfxAccelMethodQueueCreate:
    case kRgfxAccelMethodQueueDestroy:
    case kRgfxAccelMethodSubmit:
    case kRgfxAccelMethodDoorbell:
        break;
    default:
        require(false, "unknown VM selector");
    }
    if (link.avc.handle(message)) return;
    linkabi::Request request{};
    auto reply = forwardMethod(link, message, request);
    copyReply(message, reply, link.answer);
    if (reply.result || request.selector == kRgfxAccelMethodQueueCreate || request.selector == kRgfxAccelMethodQueueDestroy)
        fprintf(stderr, "reims vm method=%#x result=%#x client=%llu\n",
                request.selector, reply.result, static_cast<unsigned long long>(link.client));
}

static int runVm(const char *socket)
{
    Link link(socket, true);
    std::unique_ptr<VmSession> sessions[HK_REIMS_SESSIONS];
    struct stat region{}, named{};
    require(!fstat(link.regionFd, &region) && !lstat("metal-data", &named) && S_ISREG(named.st_mode) &&
            region.st_dev == named.st_dev && region.st_ino == named.st_ino && named.st_uid == getuid() &&
            !(named.st_mode & 077) && link.regionSize > HK_REIMS_FIRST_BLOCK, "VM region identity");
    int control = open("metal-control", O_CREAT | O_EXCL | O_RDWR | O_CLOEXEC, 0600);
    require(control >= 0 && !ftruncate(control, HK_REIMS_NATIVE_SIZE), "VM control descriptor");
    auto *box = static_cast<HkReimsControl *>(mmap(nullptr, HK_REIMS_SIZE, PROT_READ | PROT_WRITE,
                                                   MAP_SHARED, control, 0));
    require(box != MAP_FAILED, "VM control mapping");
    close(control);
    box->hello = {HK_REIMS_MAGIC, HK_REIMS_VERSION, link.regionSize};
    const bool controlled = getenv("HAKIOS_REIMS_PAUSE") != nullptr;
    const char *watch = controlled ? getenv("HAKIOS_REIMS_WATCH") : nullptr;
    const bool progress = watch && !strcmp(watch, "2");
    printf("reims vm ready %llu %u %llu %llu %llu%s", HK_REIMS_NATIVE_PA, HK_REIMS_NATIVE_SIZE,
           HK_REIMS_DATA_PA + HK_REIMS_FIRST_BLOCK, static_cast<unsigned long long>(link.regionSize - HK_REIMS_FIRST_BLOCK),
           HK_REIMS_FIRST_BLOCK, controlled ? " pause=1" : "");
    if (watch) printf(" watch=%d,%d", link.hostPid, getpid());
    puts("");
    VmQueueProgress queue;
    auto probe = [&]() -> char {
        if (!watch) return 0;
        auto features = link.method(kRgfxAccelMethodFeatures, {}, progress ? 4 : 3);
        if (features.out[2] != kRgfxSelectorMap) return 0;
        return queue.sample(progress ? features.out[3] : 0);
    };
    unsigned long long scans = 0;
    for (;;) {
        ++scans;
        bool idle = true;
        for (unsigned i = 0; i <= HK_REIMS_SESSIONS; i++) {
            auto &slot = box->boxes[i];
            uint32_t next = __atomic_load_n(&slot.request, __ATOMIC_ACQUIRE);
            if (next == slot.reply) continue;
            require(next == slot.reply + 1, "VM request sequence");
            idle = false;
            HkReimsMessage message = slot.message;
            if (i == HK_REIMS_SESSIONS) {
                releaseName(link, message);
                __atomic_store_n(&slot.reply, next, __ATOMIC_RELEASE);
                continue;
            }
            auto &session = sessions[i];
            if (message.selector == kReimsDisconnect) {
                if (session) {
                    auto client = session->link.client;
                    session.reset();
                    fprintf(stderr, "reims vm closed slot=%u client=%llu\n", i, static_cast<unsigned long long>(client));
                }
            } else {
                if (!session) {
                    session = std::make_unique<VmSession>(socket, link, slot);
                    fprintf(stderr, "reims vm opened slot=%u client=%llu\n", i,
                            static_cast<unsigned long long>(session->link.client));
                }
                serveVm(session->link, message);
            }
            slot.message = message;
            __atomic_store_n(&slot.reply, next, __ATOMIC_RELEASE);
        }
        if (controlled && (watch || idle))
            require(waitForVmWork(STDIN_FILENO, STDOUT_FILENO, scans, idle, probe), "VM control channel");
        else if (idle) usleep(500);
    }
}
