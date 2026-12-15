#ifndef HAKIOS_GUEST_RUN_H
#define HAKIOS_GUEST_RUN_H

#include <stdint.h>

/* Execute bootstub.bin from its Linux image entry. Returns 0 when the stub
 * reaches the halt HVC with the step-3 clear color in the ring. */
int hakios_guest_run(const char *path);
const char *hakios_guest_report(void);
uint32_t hakios_guest_clear(void);

#endif
