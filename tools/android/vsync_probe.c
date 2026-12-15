#include <IOKit/IOKitLib.h>
#include <mach/mach.h>
#include <mach/mach_time.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include "hakios.apkgpu.h"

enum { Clients = 2, VSync = 5, SetNotifications = 72 };

struct sample {
    uint64_t count, deadline, period, stamp, previous_stamp, fired, send, received, lost;
};

struct client {
    io_connect_t connection;
    IONotificationPortRef notifications;
    mach_port_t port;
    int requested_trace, step;
    uint64_t dropped;
    struct sample tick, *first;
};

static mach_timebase_info_data_t scale;

static void fail(const char *operation, int64_t detail) {
    fprintf(stderr, "vsync-probe error %s %lld\n", operation, (long long)detail);
    exit(1);
}

static void check(const char *operation, kern_return_t result) {
    if (result != KERN_SUCCESS) fail(operation, result);
}

static uint64_t ns(uint64_t ticks) {
    return ticks / scale.denom * scale.numer + (ticks % scale.denom) * scale.numer / scale.denom;
}

static void delivered(void *context, IOReturn result, void **args, uint32_t size) {
    struct client *client = context;
    check("receive", result);
    if (size == 6 && !client->tick.count) {
        if (!client->requested_trace) {
            uint64_t enable = 1;
            check("enable trace", IOConnectCallScalarMethod(client->connection,
                HAKIOS_APKGPU_VSYNC_TRACE_SELECTOR, &enable, 1, NULL, NULL));
            client->requested_trace = 1;
        }
        return;
    }
    if (size != HAKIOS_VSYNC_TRACE_ARGS || !client->requested_trace) fail("argument count", size);
    struct sample *tick = &client->tick;
    uint64_t count = ((uint64_t)(uintptr_t)args[5] << 32) | (uintptr_t)args[4];
    uint64_t stamp = ((uint64_t)(uintptr_t)args[1] << 32) | (uintptr_t)args[0];
    if (count <= tick->count || stamp <= tick->stamp) fail("nonmonotonic notification", count);
    tick->lost = tick->count ? count - tick->count - 1 : 0;
    client->dropped += tick->lost;
    tick->count = count;
    tick->previous_stamp = tick->stamp;
    tick->stamp = stamp;
    tick->deadline = (uintptr_t)args[HAKIOS_VSYNC_DEADLINE];
    tick->period = (uintptr_t)args[HAKIOS_VSYNC_PERIOD];
    tick->fired = (uintptr_t)args[HAKIOS_VSYNC_FIRED];
    tick->send = (uintptr_t)args[HAKIOS_VSYNC_SEND];
    if (!tick->period || tick->deadline > stamp || (stamp - tick->deadline) % tick->period ||
        tick->fired > tick->send || tick->send > tick->received) fail("timing order", count);
}

static void subscribe(struct client *client, io_service_t service, mach_port_t set, int steps) {
    client->step = -1;
    client->first = calloc((size_t)steps, sizeof(*client->first));
    if (!client->first) fail("sample allocation", steps);
    check("open", IOServiceOpen(service, mach_task_self(), 0, &client->connection));
    client->notifications = IONotificationPortCreate(0);
    if (!client->notifications) fail("notification port", 0);
    client->port = IONotificationPortGetMachPort(client->notifications);
    check("port set", mach_port_move_member(mach_task_self(), client->port, set));
    check("register", IOConnectSetNotificationPort(client->connection, VSync, client->port, 0));
    uint64_t arguments[] = { (uintptr_t)delivered, (uintptr_t)client, VSync, 0 };
    check("subscribe", IOConnectCallScalarMethod(client->connection, SetNotifications, arguments, 4, NULL, NULL));
}

int main(int argc, char **argv) {
    if (argc < 3) fail("rate sequence", argc);
    setbuf(stdout, NULL);
    check("timebase", mach_timebase_info(&scale));
    io_service_t service = IOServiceGetMatchingService(0, IOServiceMatching("IOMobileFramebuffer"));
    if (!service) fail("framebuffer", 0);
    mach_port_t set;
    check("allocate port set", mach_port_allocate(mach_task_self(), MACH_PORT_RIGHT_PORT_SET, &set));
    struct client clients[Clients] = {0};
    int steps = argc - 1;
    for (unsigned i = 0; i < Clients; i++) subscribe(&clients[i], service, set, steps);

    int ready = 0;
    while (clients[0].step < steps - 1 || clients[1].step < steps - 1) {
        union { mach_msg_header_t header; unsigned char bytes[2048]; } message;
        check("mach_msg", mach_msg(&message.header, MACH_RCV_MSG | MACH_RCV_TIMEOUT,
            0, sizeof(message), set, 5000, MACH_PORT_NULL));
        uint64_t received = mach_absolute_time();
        struct client *c = message.header.msgh_local_port == clients[0].port ? &clients[0] : &clients[1];
        uint64_t period = c->tick.period;
        c->tick.received = received;
        IODispatchCalloutFromMessage(NULL, &message.header, c->notifications);
        if (period == c->tick.period) continue;
        uint64_t period_ns = ns(c->tick.period);
        if (!period_ns) fail("zero period", c->tick.count);
        unsigned hz = (unsigned)((1000000000ull + period_ns / 2) / period_ns);
        c->step++;
        if (c->step >= steps || hz != (unsigned)atoi(argv[c->step + 1])) fail("unexpected rate", hz);
        c->first[c->step] = c->tick;
        if (!ready && clients[0].step == 0 && clients[1].step == 0) {
            ready = 1;
            static const char marker[] = "vsync-probe ready!\n";
            write(STDOUT_FILENO, marker, sizeof(marker) - 1);
        }
    }
    for (unsigned i = 0; i < Clients; i++) {
        check("close", IOServiceClose(clients[i].connection));
        IONotificationPortDestroy(clients[i].notifications);
    }
    for (unsigned i = 0; i < Clients; i++) {
        for (int j = 1; j < steps; j++) {
            struct sample *s = &clients[i].first[j];
            char line[256];
            int length = snprintf(line, sizeof(line), "vsync-probe sample %u %d %llu %llu %llu %llu %llu %llu %llu %llu %llu!\n",
                i, j, s->count, ns(s->deadline), ns(s->stamp), ns(s->fired), ns(s->send), ns(s->received),
                s->lost, (s->stamp - s->deadline) / s->period, ns(s->previous_stamp));
            if (length <= 0 || (size_t)length >= sizeof(line) || write(STDOUT_FILENO, line, length) != length)
                fail("sample output", j);
        }
        free(clients[i].first);
    }
    printf("vsync-probe done %llu %llu!\n", clients[0].dropped, clients[1].dropped);
    IOObjectRelease(service);
    return 0;
}
