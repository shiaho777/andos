#include <fcntl.h>
#include <mach/mach.h>
#include <mach-o/dyld.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/sysctl.h>
#include <unistd.h>

typedef struct {
    mach_msg_header_t header;
    uint64_t value;
    mach_msg_trailer_t trailer;
} Packet;

static int matches(const char *name, const char *expected)
{
    char value[64];
    size_t size = sizeof(value);
    return sysctlbyname(name, value, &size, NULL, 0) == 0 && size == strlen(expected) + 1 &&
           memcmp(value, expected, size) == 0;
}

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
    task_dyld_info_data_t info = {0};
    mach_msg_type_number_t count = TASK_DYLD_INFO_COUNT;
    if (task_info(mach_task_self(), TASK_DYLD_INFO, (task_info_t)&info, &count) != KERN_SUCCESS ||
        count != TASK_DYLD_INFO_COUNT || !info.all_image_info_addr || !info.all_image_info_size ||
        info.all_image_info_format != TASK_DYLD_ALL_IMAGE_INFO_64) return 8;
    puts("TASK_DYLD_INFO OK");
    if (!matches("kern.osproductversion", "16.5") || !matches("kern.osversion", "20F66") ||
        !matches("kern.osrelease", "22.5.0") || !matches("hw.machine", "iPhone10,3")) return 9;
    puts("iOS 16.5 sysctl OK");
    const char *path = "/private/var/tmp/probe";
    size_t size = strlen(argv[1]) + 1;
    char *buffer = malloc(size);
    int fd = open(path, O_CREAT | O_EXCL | O_RDWR, 0600);
    if (fd == -1 || !buffer || write(fd, argv[1], size) != (ssize_t)size ||
        pread(fd, buffer, size, 0) != (ssize_t)size || memcmp(buffer, argv[1], size)) return 3;
    struct flock lock = {.l_type = F_WRLCK, .l_whence = SEEK_SET};
    if (fcntl(fd, F_SETLK, &lock) != 0) return 10;
    lock.l_type = F_UNLCK;
    if (fcntl(fd, F_SETLK, &lock) != 0 || close(fd) || unlink(path)) return 11;
    puts("BSD record lock OK");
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
