#ifndef HAKIOS_RING_H
#define HAKIOS_RING_H

#include <stdint.h>

#define HK_CREATE_IMAGE 1u
#define HK_FRAME_END    7u
#define HK_RING_BYTES   65536u
/* B8G8R8A8 little-endian: B=0x80 G=0x60 R=0x40 A=0xFF */
/* bootstub gpu_frame(): 64x64, BGRA clear 0xFF3366CC (R=0x33 G=0x66 B=0xCC). */
#define HK_BOOT_CLEAR   0xFF3366CCu
#define HK_CTRL_PROD    8u
#define HK_CTRL_CONS    12u
#define HK_CTRL_DONE    16u

int hakios_ring_take(const uint8_t *ring, uint32_t prod, uint32_t *clear, uint32_t *frame);
/* Copy of the bootstub's one frame. Writes cons and completed_frame. */
uint32_t hakios_bootstub_present(uint32_t *frame_out);
int hakios_kvm_open(void);

#endif
