#include <dispatch/dispatch.h>
#include <fcntl.h>
#include <notify.h>
#include <stdio.h>
#include <sys/stat.h>
#include <unistd.h>

int main(void)
{
    int token;
    uint32_t status = notify_register_dispatch("com.apple.springboard.finishedstartup", &token,
        dispatch_get_main_queue(), ^(int notification) {
            const char *partial = "/private/var/idroid/home-ready.part";
            mkdir("/private/var/idroid", 0755);
            int fd = open(partial, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC | O_NOFOLLOW, 0644);
            if (fd < 0) return;
            ssize_t length = write(fd, "1\n", 2);
            if (close(fd) == 0 && length == 2 && rename(partial, "/private/var/idroid/home-ready") == 0)
                _exit(0);
            unlink(partial);
        });
    if (status != NOTIFY_STATUS_OK) return 1;
    dispatch_main();
}
