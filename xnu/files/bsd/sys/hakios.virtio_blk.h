/*
 * A virtio block device for QEMU: a disk image on the host becomes /dev/rvblk0 in the
 * guest.  Only with boot-arg virtio_blk=1.  See bsd/dev/hakios.virtio_blk.c.
 */
#ifndef _SYS_HAKIOS_VIRTIO_BLK_H_
#define _SYS_HAKIOS_VIRTIO_BLK_H_

#include <stdbool.h>
#include <sys/types.h>

void hakios_virtio_blk_init(void);
void hakios_virtio_blk_stats(void);
bool hakios_virtio_blk_dev(dev_t dev);    /* one of its devices */
const uint8_t *hakios_virtio_blk_read_view(dev_t dev, uint64_t offset, size_t length);

#endif /* _SYS_HAKIOS_VIRTIO_BLK_H_ */
