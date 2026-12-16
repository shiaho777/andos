#pragma once
#include <cerrno>
#include <cstdio>
#include <poll.h>
#include <unistd.h>

static bool vmControlByte(int fd, char value, bool send)
{
    char byte = value;
    ssize_t size;
    do {
        size = send ? write(fd, &byte, 1) : read(fd, &byte, 1);
    } while (size < 0 && errno == EINTR);
    return size == 1 && byte == value;
}

static bool waitForVmWork(int input, int output, unsigned long long scans)
{
    pollfd command{input, POLLIN, 0};
    const timespec delay{0, 500000};
    int ready = ppoll(&command, 1, &delay, nullptr);
    if (ready <= 0) return ready == 0 || errno == EINTR;
    if (!(command.revents & POLLIN) || !vmControlByte(input, 'P', false)) return false;
    fprintf(stderr, "reims vm paused scans=%llu\n", scans);
    if (!vmControlByte(output, 'P', true) || !vmControlByte(input, 'R', false)) return false;
    fprintf(stderr, "reims vm resumed scans=%llu\n", scans);
    return vmControlByte(output, 'R', true);
}
