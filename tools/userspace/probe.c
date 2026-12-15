#include <fcntl.h>
#include <mach/mach.h>
#include <mach-o/dyld.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

typedef struct {
    mach_msg_header_t header;
    uint64_t value;
    mach_msg_trailer_t trailer;
} Packet;

static void *send_packet(void *arg)
{
    Packet packet = {0};
    packet.header.msgh_bits = MACH_MSGH_BITS(MACH_MSG_TYPE_MAKE_SEND, 0);
    packet.header.msgh_remote_port = *(mach_port_t *)arg;
    packet.header.msgh_id = 73;
    packet.value = 0x41524d3634;
    mach_msg_return_t result = mach_msg(&packet.header, MACH_SEND_MSG | MACH_SEND_TIMEOUT,
        sizeof(packet) - sizeof(packet.trailer), 0, MACH_PORT_NULL, 3000, MACH_PORT_NULL);
    return result == MACH_MSG_SUCCESS ? arg : NULL;
}

int main(int argc, char **argv)
{
    if (argc != 2 || !*argv[1] || strlen(argv[1]) > 64 || getpid() <= 0) return 1;
    int system = 0;
    for (uint32_t i = 0; i < _dyld_image_count(); i++) {
        const char *name = _dyld_get_image_name(i);
        if (name && !strcmp(name, "/usr/lib/libSystem.B.dylib")) system = 1;
    }
    if (!system) return 2;
    puts("dyld + libSystem OK");
    const char *path = "/private/var/tmp/probe";
    size_t size = strlen(argv[1]) + 1;
    char *buffer = malloc(size);
    int fd = open(path, O_CREAT | O_EXCL | O_RDWR, 0600);
    if (fd == -1 || !buffer || write(fd, argv[1], size) != (ssize_t)size ||
        pread(fd, buffer, size, 0) != (ssize_t)size || memcmp(buffer, argv[1], size) ||
        close(fd) || unlink(path)) return 3;
    free(buffer);
    puts("BSD file roundtrip OK");
    mach_port_t port;
    if (mach_port_allocate(mach_task_self(), MACH_PORT_RIGHT_RECEIVE, &port) != KERN_SUCCESS) return 4;
    pthread_t worker;
    if (pthread_create(&worker, NULL, send_packet, &port)) return 5;
    Packet packet = {0};
    mach_msg_return_t result = mach_msg(&packet.header, MACH_RCV_MSG | MACH_RCV_TIMEOUT,
        0, sizeof(packet), port, 5000, MACH_PORT_NULL);
    void *sent = NULL;
    if (pthread_join(worker, &sent) || sent != &port || result != MACH_MSG_SUCCESS ||
        packet.header.msgh_id != 73 || packet.value != 0x41524d3634) return 6;
    if (mach_port_mod_refs(mach_task_self(), port, MACH_PORT_RIGHT_RECEIVE, -1) != KERN_SUCCESS) return 7;
    printf("pthread + Mach IPC OK %s\n", argv[1]);
    return 0;
}
