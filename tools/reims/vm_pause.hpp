#pragma once
#include <cerrno>
#include <cstdint>
#include <cstdio>
#include <poll.h>
#include <unistd.h>

struct VmQueueProgress {
    uint64_t previous = 0;

    char sample(uint64_t pending)
    {
        const bool unchanged = pending && pending == previous;
        previous = pending;
        return unchanged ? 'B' : 'H';
    }
};

static bool vmTransfer(int fd, char &byte, bool send)
{
    ssize_t size;
    do {
        size = send ? write(fd, &byte, 1) : read(fd, &byte, 1);
    } while (size < 0 && errno == EINTR);
    return size == 1;
}

static bool vmControlByte(int fd, char value, bool send)
{
    char byte = value;
    return vmTransfer(fd, byte, send) && byte == value;
}

template <typename Probe>
static bool waitForVmWork(int input, int output, unsigned long long scans, bool idle, Probe probe)
{
    pollfd command{input, POLLIN, 0};
    const timespec delay{0, idle ? 500000L : 0L};
    int ready = ppoll(&command, 1, &delay, nullptr);
    if (ready <= 0) return ready == 0 || errno == EINTR;
    if (!(command.revents & POLLIN)) return false;
    char byte;
    if (!vmTransfer(input, byte, false)) return false;
    if (byte == 'H') {
        const char reply = probe();
        return (reply == 'H' || reply == 'B') && vmControlByte(output, reply, true);
    }
    if (byte != 'P') return false;
    fprintf(stderr, "reims vm paused scans=%llu\n", scans);
    if (!vmControlByte(output, 'P', true) || !vmControlByte(input, 'R', false)) return false;
    fprintf(stderr, "reims vm resumed scans=%llu\n", scans);
    return vmControlByte(output, 'R', true);
}
