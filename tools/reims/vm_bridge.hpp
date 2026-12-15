#pragma once
#include <fcntl.h>
#include <thread>

static_assert(sizeof(HkReimsMailbox) <= HK_REIMS_SIZE);
static_assert(HK_REIMS_FIRST_BLOCK == RGFX_ALLOCATIONS_OFFSET);

static void serveVm(Link &link, HkReimsMailbox *box, uint32_t seq)
{
    HkReimsMessage message = box->message;
    switch (message.selector) {
    case kRgfxAccelMethodFeatures:
    case kRgfxAccelMethodDeviceInfo:
    case kRgfxAccelMethodOpenContext:
    case kRgfxAccelMethodResourceIds:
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
    linkabi::Request request{};
    auto reply = forwardMethod(link, message, request);
    copyReply(message, reply, link.answer);
    box->message = message;
    __atomic_store_n(&box->reply, seq, __ATOMIC_RELEASE);
    if (reply.result || request.selector == kRgfxAccelMethodQueueCreate || request.selector == kRgfxAccelMethodQueueDestroy)
        fprintf(stderr, "reims vm method=%#x result=%#x\n", request.selector, reply.result);
}

static int runVm(const char *socket)
{
    Link link(socket, true);
    Link events(socket, true, &link);
    struct stat region{}, named{};
    require(!fstat(link.regionFd, &region) && !lstat("metal-data", &named) && S_ISREG(named.st_mode) &&
            region.st_dev == named.st_dev && region.st_ino == named.st_ino && named.st_uid == getuid() &&
            !(named.st_mode & 077) && link.regionSize > HK_REIMS_FIRST_BLOCK, "VM region identity");
    int control = open("metal-control", O_CREAT | O_EXCL | O_RDWR | O_CLOEXEC, 0600);
    require(control >= 0 && !ftruncate(control, HK_REIMS_NATIVE_SIZE), "VM control descriptor");
    auto *box = static_cast<HkReimsMailbox *>(mmap(nullptr, HK_REIMS_SIZE, PROT_READ | PROT_WRITE,
                                                   MAP_SHARED, control, 0));
    require(box != MAP_FAILED, "VM control mapping");
    close(control);
    box->hello = {HK_REIMS_MAGIC, HK_REIMS_VERSION, link.regionSize};
    printf("reims vm ready %llu %u %llu %llu %llu\n", HK_REIMS_NATIVE_PA, HK_REIMS_NATIVE_SIZE,
           HK_REIMS_DATA_PA + HK_REIMS_FIRST_BLOCK, static_cast<unsigned long long>(link.regionSize - HK_REIMS_FIRST_BLOCK),
           HK_REIMS_FIRST_BLOCK);
    std::thread([&events, box] {
        uint64_t wakes = 0;
        for (;;) {
            auto answer = events.method(kRgfxAccelMethodWaitCompletions, {wakes}, 1);
            wakes = answer.out[0];
            __atomic_store_n(&box->wakes, wakes, __ATOMIC_RELEASE);
            if (wakes <= 8) fprintf(stderr, "reims vm wake=%llu\n", static_cast<unsigned long long>(wakes));
        }
    }).detach();
    uint32_t seq = 0;
    for (;;) {
        uint32_t next = __atomic_load_n(&box->request, __ATOMIC_ACQUIRE);
        if (next == seq) {
            usleep(500);
            continue;
        }
        require(next == seq + 1, "VM request sequence");
        seq = next;
        serveVm(link, box, seq);
    }
}
