#include <cassert>
#include <chrono>
#include <sys/socket.h>
#include <thread>
#include "vm_pause.hpp"

static bool waitForVmWork(int input, int output, unsigned long long scans)
{
    return waitForVmWork(input, output, scans, true, [] { return '\0'; });
}

static bool receive(int fd, char expected)
{
    pollfd reply{fd, POLLIN, 0};
    return poll(&reply, 1, 2000) == 1 && vmControlByte(fd, expected, false);
}

static void cycle(int fd, int peer, unsigned long long scans, char resume)
{
    assert(vmControlByte(peer, 'P', true));
    std::thread worker([=] {
        assert(waitForVmWork(fd, fd, scans) == (resume == 'R'));
    });
    assert(receive(peer, 'P'));
    pollfd reply{peer, POLLIN, 0};
    assert(poll(&reply, 1, 80) == 0);
    if (resume) assert(vmControlByte(peer, resume, true));
    else assert(shutdown(peer, SHUT_WR) == 0);
    if (resume == 'R') assert(receive(peer, 'R'));
    worker.join();
}

int main()
{
    int pair[2];
    assert(socketpair(AF_UNIX, SOCK_STREAM, 0, pair) == 0);
    const auto begin = std::chrono::steady_clock::now();
    for (int i = 0; i < 10; ++i) assert(waitForVmWork(pair[0], pair[1], i));
    assert(std::chrono::steady_clock::now() - begin >= std::chrono::milliseconds(4));
    cycle(pair[0], pair[1], 11, 'R');
    VmQueueProgress queue;
    auto sample = [&](uint64_t pending, char expected, bool idle) {
        assert(vmControlByte(pair[1], 'H', true));
        assert(waitForVmWork(pair[0], pair[0], 12, idle, [&] { return queue.sample(pending); }));
        assert(receive(pair[1], expected));
    };
    sample(0, 'H', true);
    sample(0, 'H', false);
    sample(1, 'H', true);
    sample(1, 'B', false);
    sample(1, 'B', true);
    sample(1ULL << 40, 'H', false);
    sample(0, 'H', true);
    assert(vmControlByte(pair[1], 'H', true));
    assert(!waitForVmWork(pair[0], pair[0], 12));
    pollfd reply{pair[1], POLLIN, 0};
    assert(poll(&reply, 1, 80) == 0);
    cycle(pair[0], pair[1], 12, 'R');
    assert(vmControlByte(pair[1], 'R', true));
    assert(!waitForVmWork(pair[0], pair[0], 13));
    cycle(pair[0], pair[1], 14, 'P');
    cycle(pair[0], pair[1], 15, 0);
    assert(!waitForVmWork(pair[0], pair[0], 16));
    close(pair[0]);
    close(pair[1]);
    puts("VM heartbeat, pause, resume, invalid commands and disconnect passed");
}
