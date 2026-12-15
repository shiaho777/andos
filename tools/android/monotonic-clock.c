#include <stdio.h>
#include <time.h>

int main(void)
{
    while (getchar() != EOF) {
        struct timespec now;
        if (clock_gettime(CLOCK_MONOTONIC, &now)) return 1;
        printf("%lld\n", (long long)now.tv_sec * 1000000000LL + now.tv_nsec);
        fflush(stdout);
    }
    return 0;
}
