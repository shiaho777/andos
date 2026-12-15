/*
 * A virtio block device, so that a disk image on the host can be a block device in the
 * guest (/dev/rvblk0).  Only with boot-arg virtio_blk=1: the bus address is QEMU's and
 * means nothing on the phone.
 *
 * This exists for the APFS driver.  The volume in ios165/rootfs.dmg is 5.6 GB, which is
 * too much to hold in guest memory as a RAM disk the way this port's own images are held, and the
 * point of reading APFS is to read a real image rather than one cut down to fit.  QEMU
 * serves it straight off the host's disk:
 *
 *   -drive file=rootfs.apfs,format=raw,if=none,id=d,readonly=on
 *   -device virtio-blk-device,drive=d
 *
 * Under QEMU's "virt" machine the transport is virtio-mmio and must be the current one,
 * not "legacy" (-global virtio-mmio.force-legacy=false).
 *
 */

#include <kern/clock.h>
#include <kern/locks.h>
#include <kern/sched_prim.h>
#include <kern/thread.h>
#include <libkern/libkern.h>
#include <mach/mach_types.h>
#include <mach/vm_param.h>
#include <miscfs/devfs/devfs.h>
#include <pexpert/pexpert.h>
#include <sys/buf.h>
#include <sys/conf.h>
#include <sys/disk.h>
#include <sys/errno.h>
#include <sys/systm.h>
#include <sys/hakios.virtio_blk.h>
#include <vm/memory_types.h>
#include <vm/vm_kern.h>

extern vm_offset_t ml_io_map(vm_offset_t phys_addr, vm_size_t size);
extern vm_map_address_t pmap_map(vm_map_address_t va, vm_offset_t start, vm_offset_t end, vm_prot_t prot, unsigned int flags);
extern uint64_t kvtophys(vm_offset_t va);
extern kern_return_t gic_v3_spi_attach(uint32_t intid, bool edge, void (*handler)(void *, uint32_t), void *context);
extern uint64_t gic_v3_spi_count(uint32_t intid);

#define VIRTIO_BUS              0x0a000000UL    /* QEMU virt: 32 transports of 0x200 bytes */
#define VIRTIO_SLOTS            32
#define VIRTIO_SLOT_SIZE        0x200
#define VIRTIO_SPI_ID_BASE      48u

#define VIRTIO_MAGIC            0x000           /* "virt" */
#define VIRTIO_VERSION          0x004
#define VIRTIO_DEVICE_ID        0x008
#define VIRTIO_DEVICE_FEATURES  0x010
#define VIRTIO_DEVICE_FEATURES_SEL 0x014
#define VIRTIO_DRIVER_FEATURES  0x020
#define VIRTIO_DRIVER_FEATURES_SEL 0x024
#define VIRTIO_QUEUE_SEL        0x030
#define VIRTIO_QUEUE_NUM_MAX    0x034
#define VIRTIO_QUEUE_NUM        0x038
#define VIRTIO_QUEUE_READY      0x044
#define VIRTIO_QUEUE_NOTIFY     0x050
#define VIRTIO_INTERRUPT_STATUS 0x060
#define VIRTIO_INTERRUPT_ACK    0x064
#define VIRTIO_STATUS           0x070
#define VIRTIO_QUEUE_DESC       0x080
#define VIRTIO_QUEUE_DRIVER     0x090
#define VIRTIO_QUEUE_DEVICE     0x0a0
#define VIRTIO_CONFIG           0x100           /* the device's own configuration */

#define VIRTIO_ID_BLOCK         2
#define STATUS_ACKNOWLEDGE      1
#define STATUS_DRIVER           2
#define STATUS_DRIVER_OK        4
#define STATUS_FEATURES_OK      8

#define QUEUE_SIZE              64
#define DESC_F_NEXT             1
#define DESC_F_WRITE            2
#define AVAIL_F_NO_INTERRUPT    1

/* the request types we use */
#define VIRTIO_BLK_T_IN         0
#define VIRTIO_BLK_T_OUT        1
#define VIRTIO_BLK_T_FLUSH      4
#define VIRTIO_BLK_S_OK         0
#define VIRTIO_BLK_F_RO         (1U << 5)
#define VIRTIO_BLK_F_FLUSH      (1U << 9)
#define APK_STATE_SECTORS       8388616ULL

#define VIRTIO_BLK_SECTOR       512             /* virtio-blk counts in these, always */

/*
 * The most one request may carry.  A request needs one descriptor for its header, one for
 * its status byte and one per page of the data, so this bounds the chain well inside the
 * queue.
 */
#define BLK_MAX_XFER            (256 * 1024)
#define BLK_MAX_DATA_DESC       (BLK_MAX_XFER / PAGE_SIZE + 1)
#define BLK_CACHE_BLOCK         (128u * 1024u)
#define BLK_CACHE_LINES         64u

struct vq_desc {
	uint64_t addr;
	uint32_t len;
	uint16_t flags;
	uint16_t next;
};
struct vq_avail {
	uint16_t flags;
	uint16_t idx;
	uint16_t ring[QUEUE_SIZE];
};
struct vq_used {
	uint16_t flags;
	uint16_t idx;
	struct {
		uint32_t id;
		uint32_t len;
	} ring[QUEUE_SIZE];
};
struct blk_req_hdr {
	uint32_t type;
	uint32_t reserved;
	uint64_t sector;
};

struct blk_read_cache {
	vm_offset_t          base;
	uint64_t             tags[BLK_CACHE_LINES];
	uint64_t             hits, misses;
};

/* the ring and the small request pieces share one page */
#define OFFSET_DESC             0x0000
#define OFFSET_AVAIL            0x0400
#define OFFSET_USED             0x0800
#define OFFSET_HDR              0x0c00
#define OFFSET_STATUS           0x0c40

struct blk_device {
	vm_offset_t          regs;
	vm_offset_t          page;
	uint64_t             page_phys;
	struct vq_desc      *desc;
	struct vq_avail     *avail;
	struct vq_used      *used;
	struct blk_req_hdr  *hdr;
	volatile uint8_t    *status;
	uint16_t             seen;      /* how far the used ring has been read */
	uint32_t             irq;
	uint64_t             capacity;  /* in 512-byte sectors */
	lck_mtx_t            lock;
	struct blk_read_cache *cache;
	const uint8_t        *mapped;
	uint64_t             mapped_extent;
	uint64_t             mapped_reads, mapped_bytes;
	bool                 ready, writable, failed;
};

static LCK_GRP_DECLARE(blk_lck_grp, "hakios-virtio-blk");
static struct blk_device blk_devices[2];
static struct blk_read_cache system_cache;
static int blk_bmajor = -1, blk_cmajor = -1;

/* One of this driver's devices: every request is a trip through the hypervisor */
bool
hakios_virtio_blk_dev(dev_t dev)
{
	return (blk_bmajor >= 0 && major(dev) == blk_bmajor) ||
	       (blk_cmajor >= 0 && major(dev) == blk_cmajor);
}

static inline uint32_t
reg_read(struct blk_device *d, uint32_t reg)
{
	return *(volatile uint32_t *)(d->regs + reg);
}

static inline void
reg_write(struct blk_device *d, uint32_t reg, uint32_t value)
{
	*(volatile uint32_t *)(d->regs + reg) = value;
}

static inline void
reg_write64(struct blk_device *d, uint32_t reg, uint64_t value)
{
	reg_write(d, reg, (uint32_t)value);
	reg_write(d, reg + 4, (uint32_t)(value >> 32));
}

static void
blk_irq(void *context, __unused uint32_t intid)
{
	struct blk_device *d = context;
	uint32_t status = reg_read(d, VIRTIO_INTERRUPT_STATUS);
	reg_write(d, VIRTIO_INTERRUPT_ACK, status);
	if (status & 1u) thread_wakeup((event_t)&d->used->idx);
}

/*
 * One read.  `data` is kernel memory that need not be page aligned and whose pages need
 * not be next to each other in physical memory, so it goes on the queue a page at a time.
 */
static int
blk_transfer_locked(struct blk_device *d, uint32_t type, uint64_t offset, void *data, size_t len)
{
	vm_offset_t va = (vm_offset_t)data;
	uint16_t idx = 0;
	size_t done = 0;
	uint64_t deadline;
	int error = 0;

	if (d->failed) {
		return EIO;
	}

	d->hdr->type = type;
	d->hdr->reserved = 0;
	d->hdr->sector = offset / VIRTIO_BLK_SECTOR;
	*d->status = 0xff;

	/* descriptor 0: the header, which the device reads */
	d->desc[0].addr = d->page_phys + OFFSET_HDR;
	d->desc[0].len = sizeof(struct blk_req_hdr);
	d->desc[0].flags = DESC_F_NEXT;
	d->desc[0].next = 1;
	idx = 1;

	/* then the data, one descriptor per run of bytes inside a page */
	while (done < len) {
		vm_offset_t at = va + done;
		size_t chunk = PAGE_SIZE - (at & PAGE_MASK);

		if (chunk > len - done) {
			chunk = len - done;
		}
		if (idx >= 1 + BLK_MAX_DATA_DESC) {
			return EINVAL;
		}
		d->desc[idx].addr = kvtophys(at);
		d->desc[idx].len = (uint32_t)chunk;
		d->desc[idx].flags = DESC_F_NEXT | (type == VIRTIO_BLK_T_IN ? DESC_F_WRITE : 0);
		d->desc[idx].next = (uint16_t)(idx + 1);
		idx++;
		done += chunk;
	}

	/* last: the status byte, which the device writes */
	d->desc[idx].addr = d->page_phys + OFFSET_STATUS;
	d->desc[idx].len = 1;
	d->desc[idx].flags = DESC_F_WRITE;
	d->desc[idx].next = 0;

	d->avail->flags = d->irq != 0 ? 0 : AVAIL_F_NO_INTERRUPT;
	d->avail->ring[d->avail->idx % QUEUE_SIZE] = 0;         /* the chain starts at 0 */
	__builtin_arm_dmb(0xb);
	d->avail->idx++;
	__builtin_arm_dmb(0xb);
	reg_write(d, VIRTIO_QUEUE_NOTIFY, 0);

	if (d->irq != 0 && __atomic_load_n(&d->used->idx, __ATOMIC_ACQUIRE) == d->seen) {
		uint64_t irq_deadline;
		clock_interval_to_deadline(4, NSEC_PER_MSEC, &irq_deadline);
		if (assert_wait_deadline((event_t)&d->used->idx, THREAD_UNINT, irq_deadline) == THREAD_WAITING) {
			if (__atomic_load_n(&d->used->idx, __ATOMIC_ACQUIRE) == d->seen) {
				thread_block(THREAD_CONTINUE_NULL);
			} else {
				clear_wait(current_thread(), THREAD_AWAKENED);
			}
		}
	}

	/* wait for it to come back; a read off the host's disk should take microseconds */
	clock_interval_to_deadline(10, NSEC_PER_SEC, &deadline);
	for (;;) {
		uint16_t completed = __atomic_load_n(&d->used->idx, __ATOMIC_ACQUIRE);
		if (completed != d->seen) {
			d->seen = completed;
			break;
		}
		if (mach_absolute_time() > deadline) {
			printf("virtio-blk: request %u of %lu bytes at %llu went unanswered\n",
			    type, (unsigned long)len, offset);
			d->failed = true;
			return EIO;
		}
		delay(10);
	}
	if (d->irq == 0) reg_write(d, VIRTIO_INTERRUPT_ACK, reg_read(d, VIRTIO_INTERRUPT_STATUS));

	if (*d->status != VIRTIO_BLK_S_OK) {
		printf("virtio-blk: request %u of %lu bytes at %llu failed with status %u\n",
		    type, (unsigned long)len, offset, *d->status);
		error = EIO;
	}
	return error;
}

static int
blk_read_cached(struct blk_device *d, uint64_t offset, uint8_t *output, size_t length)
{
	struct blk_read_cache *cache = d->cache;
	while (length != 0) {
		uint64_t block = offset / BLK_CACHE_BLOCK;
		unsigned index = (block ^ (block >> 6) ^ (block >> 12)) & (BLK_CACHE_LINES - 1);
		uint8_t *line = (uint8_t *)(cache->base + index * BLK_CACHE_BLOCK);
		size_t within = (size_t)(offset % BLK_CACHE_BLOCK);
		size_t chunk = MIN(length, BLK_CACHE_BLOCK - within);
		if (cache->tags[index] != block + 1) {
			uint64_t start = block * BLK_CACHE_BLOCK;
			size_t available = (size_t)MIN((uint64_t)BLK_CACHE_BLOCK, d->capacity * VIRTIO_BLK_SECTOR - start);
			cache->tags[index] = 0;
			cache->misses++;
			int error = blk_transfer_locked(d, VIRTIO_BLK_T_IN, start, line, available);
			if (error) {
				return blk_transfer_locked(d, VIRTIO_BLK_T_IN, offset, output, length);
			}
			cache->tags[index] = block + 1;
		} else {
			cache->hits++;
		}
		memcpy(output, line + within, chunk);
		offset += chunk;
		output += chunk;
		length -= chunk;
	}
	return 0;
}

static bool
blk_map_system_disk(struct blk_device *d)
{
	static uint8_t header[4096] __attribute__((aligned(4096)));
	uint64_t physical = 0, bytes = 0;
	uint64_t capacity = d->capacity * VIRTIO_BLK_SECTOR;
	vm_offset_t address = 0;

	if (!PE_parse_boot_argn("apk_disk_pa", &physical, sizeof(physical)) ||
	    !PE_parse_boot_argn("apk_disk_size", &bytes, sizeof(bytes)) ||
	    physical != 0x100000000ULL || bytes < sizeof(header) || bytes > (5ULL << 30) ||
	    bytes > capacity || capacity - bytes >= 65536 ||
	    (bytes != capacity && bytes != round_page(bytes))) {
		return false;
	}
	if (blk_transfer_locked(d, VIRTIO_BLK_T_IN, 0, header, sizeof(header)) != 0) {
		return false;
	}
	vm_size_t extent = round_page(bytes);
	if (kmem_alloc(kernel_map, &address, extent, KMA_PAGEABLE | KMA_DATA, VM_KERN_MEMORY_IOKIT) != KERN_SUCCESS) {
		return false;
	}
	pmap_map(address, physical, physical + extent, VM_PROT_READ, VM_MEM_COHERENT);
	if (memcmp((const void *)address, header, sizeof(header)) != 0) {
		kmem_free(kernel_map, address, extent);
		return false;
	}
	d->mapped = (const void *)address;
	d->mapped_extent = bytes;
	printf("virtio-blk: using read-only mapped system disk, %llu bytes\n", bytes);
	return true;
}

static int
blk_transfer(struct blk_device *d, uint32_t type, uint64_t offset, void *data, size_t len)
{
	if (type != VIRTIO_BLK_T_FLUSH &&
	    (len == 0 || len > BLK_MAX_XFER || len % VIRTIO_BLK_SECTOR != 0 ||
	    offset % VIRTIO_BLK_SECTOR != 0 || offset / VIRTIO_BLK_SECTOR >= d->capacity ||
	    len / VIRTIO_BLK_SECTOR > d->capacity - offset / VIRTIO_BLK_SECTOR)) {
		return EINVAL;
	}
	if (d->mapped != NULL && type == VIRTIO_BLK_T_IN &&
	    offset <= d->mapped_extent && len <= d->mapped_extent - offset) {
		memcpy(data, d->mapped + offset, len);
		__atomic_fetch_add(&d->mapped_reads, 1, __ATOMIC_RELAXED);
		__atomic_fetch_add(&d->mapped_bytes, len, __ATOMIC_RELAXED);
		return 0;
	}
	lck_mtx_lock(&d->lock);
	int error = d->cache != NULL && !d->failed && type == VIRTIO_BLK_T_IN && len <= BLK_CACHE_BLOCK ?
	    blk_read_cached(d, offset, data, len) : blk_transfer_locked(d, type, offset, data, len);
	lck_mtx_unlock(&d->lock);
	return error;
}

void
hakios_virtio_blk_stats(void)
{
	struct blk_device *d = &blk_devices[0];
	if (d->ready && d->mapped != NULL) {
		printf("virtio-blk: mapped system disk: %llu reads, %llu bytes\n",
		    __atomic_load_n(&d->mapped_reads, __ATOMIC_RELAXED),
		    __atomic_load_n(&d->mapped_bytes, __ATOMIC_RELAXED));
		return;
	}
	if (!d->ready || d->cache == NULL) {
		return;
	}
	lck_mtx_lock(&d->lock);
	uint64_t hits = d->cache->hits, misses = d->cache->misses;
	lck_mtx_unlock(&d->lock);
	printf("virtio-blk: system read cache: %llu hits, %llu misses\n", hits, misses);
	if (d->irq != 0) {
		printf("virtio-blk: system disk interrupt %u: %llu completions\n", d->irq, gic_v3_spi_count(d->irq));
	}
}

/* ---- the block device ---- */

static struct blk_device *
blk_for_device(dev_t dev)
{
	unsigned index = (unsigned)minor(dev);

	return index < sizeof(blk_devices) / sizeof(blk_devices[0]) && blk_devices[index].ready ?
	       &blk_devices[index] : NULL;
}

const uint8_t *
hakios_virtio_blk_read_view(dev_t dev, uint64_t offset, size_t length)
{
	if (blk_bmajor < 0 || major(dev) != blk_bmajor) {
		return NULL;
	}
	struct blk_device *disk = blk_for_device(dev);
	if (disk == NULL || disk->writable || disk->mapped == NULL) {
		return NULL;
	}
	uint64_t size = disk->mapped_extent;
	return offset <= size && length <= size - offset ? disk->mapped + offset : NULL;
}

static int
blk_dev_open(dev_t dev, int flags, __unused int devtype, __unused proc_t p)
{
	struct blk_device *d = blk_for_device(dev);

	if (d == NULL) {
		return ENXIO;
	}
	if ((flags & FWRITE) && !d->writable) {
		return EROFS;
	}
	return 0;
}

static int
blk_dev_close(__unused dev_t dev, __unused int flags, __unused int devtype,
    __unused proc_t p)
{
	return 0;
}

static void
blk_dev_strategy(buf_t bp)
{
	struct blk_device *d = blk_for_device(buf_device(bp));
	bool read = (buf_flags(bp) & B_READ) != 0;
	uint64_t offset;
	size_t len;
	int error;

	if (d == NULL) {
		buf_seterror(bp, ENXIO);
		buf_biodone(bp);
		return;
	}
	if (!read && !d->writable) {
		buf_seterror(bp, EROFS);
		buf_biodone(bp);
		return;
	}
	offset = (uint64_t)buf_blkno(bp) * VIRTIO_BLK_SECTOR;
	len = buf_count(bp);

	/* trim a request that runs off the end, and refuse one that starts past it */
	if (offset >= d->capacity * VIRTIO_BLK_SECTOR) {
		buf_seterror(bp, offset == d->capacity * VIRTIO_BLK_SECTOR ? 0 : EINVAL);
		buf_setresid(bp, buf_count(bp));
		buf_biodone(bp);
		return;
	}
	if (offset + len > d->capacity * VIRTIO_BLK_SECTOR) {
		len = (size_t)(d->capacity * VIRTIO_BLK_SECTOR - offset);
	}

	error = 0;
	{
		uint8_t *dst = (uint8_t *)buf_dataptr(bp);
		size_t done = 0;

		while (done < len && error == 0) {
			size_t chunk = len - done;

			if (chunk > BLK_MAX_XFER) {
				chunk = BLK_MAX_XFER;
			}
			error = blk_transfer(d, read ? VIRTIO_BLK_T_IN : VIRTIO_BLK_T_OUT, offset + done, dst + done, chunk);
			if (!error) {
				done += chunk;
			}
		}
		buf_setresid(bp, (uint32_t)(buf_count(bp) - done));
	}
	if (error) {
		buf_seterror(bp, error);
	}
	buf_biodone(bp);
}

static int
blk_dev_ioctl(dev_t dev, u_long cmd, caddr_t data, int fflag,
    __unused proc_t p)
{
	struct blk_device *d = blk_for_device(dev);

	if (d == NULL) {
		return ENXIO;
	}
	switch (cmd) {
	case DKIOCGETBLOCKSIZE:
		*(uint32_t *)data = VIRTIO_BLK_SECTOR;
		return 0;
	case DKIOCSETBLOCKSIZE:
		/*
		 * spec_open() sets the block size to 512 to count the device in 512-byte
		 * blocks and then sets it back, and treats a refusal of either as the device
		 * being broken (ENXIO).  virtio-blk counts in 512-byte sectors and nothing
		 * else, so that is the only size to agree to.
		 */
		if (*(uint32_t *)data != VIRTIO_BLK_SECTOR) {
			return EINVAL;
		}
		return 0;
	case DKIOCGETBLOCKCOUNT:
		*(uint64_t *)data = d->capacity;
		return 0;
	case DKIOCISWRITABLE:
		*(uint32_t *)data = d->writable;
		return 0;
	case DKIOCSYNCHRONIZECACHE:
		return d->writable && (fflag & FWRITE) ? blk_transfer(d, VIRTIO_BLK_T_FLUSH, 0, NULL, 0) : EROFS;
	case DKIOCGETMAXBLOCKCOUNTREAD:
		*(uint64_t *)data = BLK_MAX_XFER / VIRTIO_BLK_SECTOR;
		return 0;
	default:
		return ENOTTY;
	}
}

static int
blk_dev_size(dev_t dev)
{
	return blk_for_device(dev) != NULL ? VIRTIO_BLK_SECTOR : -1;
}

static int
blk_dev_read(__unused dev_t dev, struct uio *uio, __unused int ioflag)
{
	/* the character device is here so that tools can see the disk; reads go by buffer */
	return physio(blk_dev_strategy, NULL, dev, B_READ, minphys, uio, VIRTIO_BLK_SECTOR);
}

static int
blk_dev_write(dev_t dev, struct uio *uio, __unused int ioflag)
{
	return physio(blk_dev_strategy, NULL, dev, B_WRITE, minphys, uio, VIRTIO_BLK_SECTOR);
}

static const struct bdevsw blk_bdevsw = {
	.d_open     = blk_dev_open,
	.d_close    = blk_dev_close,
	.d_strategy = blk_dev_strategy,
	.d_ioctl    = blk_dev_ioctl,
	.d_dump     = eno_dump,
	.d_psize    = blk_dev_size,
	.d_type     = D_DISK,
};

static const struct cdevsw blk_cdevsw = {
	.d_open       = blk_dev_open,
	.d_close      = blk_dev_close,
	.d_read       = blk_dev_read,
	.d_write      = blk_dev_write,
	.d_ioctl      = blk_dev_ioctl,
	.d_stop       = eno_stop,
	.d_reset      = eno_reset,
	.d_ttys       = NULL,
	.d_select     = eno_select,
	.d_mmap       = eno_mmap,
	.d_strategy   = eno_strat,
	.d_reserved_1 = eno_getc,
	.d_reserved_2 = eno_putc,
	.d_type       = D_DISK,
};

/* ---- bringing it up ---- */

static bool
blk_attach(struct blk_device *d, int slot)
{
	uint32_t cap_lo, cap_hi;

	if (kmem_alloc(kernel_map, &d->page, PAGE_SIZE,
	    KMA_KOBJECT | KMA_ZERO | KMA_DATA, VM_KERN_MEMORY_IOKIT) != KERN_SUCCESS) {
		return false;
	}
	d->page_phys = kvtophys(d->page);
	d->desc = (struct vq_desc *)(d->page + OFFSET_DESC);
	d->avail = (struct vq_avail *)(d->page + OFFSET_AVAIL);
	d->used = (struct vq_used *)(d->page + OFFSET_USED);
	d->hdr = (struct blk_req_hdr *)(d->page + OFFSET_HDR);
	d->status = (volatile uint8_t *)(d->page + OFFSET_STATUS);

	reg_write(d, VIRTIO_STATUS, 0);         /* reset */
	reg_write(d, VIRTIO_STATUS, STATUS_ACKNOWLEDGE);
	reg_write(d, VIRTIO_STATUS, STATUS_ACKNOWLEDGE | STATUS_DRIVER);
	reg_write(d, VIRTIO_DRIVER_FEATURES_SEL, 0);
	reg_write(d, VIRTIO_DRIVER_FEATURES, d->writable ? VIRTIO_BLK_F_FLUSH : 0);
	reg_write(d, VIRTIO_DRIVER_FEATURES_SEL, 1);
	reg_write(d, VIRTIO_DRIVER_FEATURES, 1);
	reg_write(d, VIRTIO_STATUS, STATUS_ACKNOWLEDGE | STATUS_DRIVER | STATUS_FEATURES_OK);
	if (!(reg_read(d, VIRTIO_STATUS) & STATUS_FEATURES_OK)) {
		printf("virtio-blk: slot %d: features refused\n", slot);
		return false;
	}

	cap_lo = reg_read(d, VIRTIO_CONFIG);
	cap_hi = reg_read(d, VIRTIO_CONFIG + 4);
	d->capacity = ((uint64_t)cap_hi << 32) | cap_lo;
	if (d->capacity == 0) {
		printf("virtio-blk: slot %d: the disk is empty\n", slot);
		return false;
	}

	reg_write(d, VIRTIO_QUEUE_SEL, 0);
	if (reg_read(d, VIRTIO_QUEUE_NUM_MAX) < QUEUE_SIZE) {
		printf("virtio-blk: slot %d: request queue of %u\n", slot,
		    reg_read(d, VIRTIO_QUEUE_NUM_MAX));
		return false;
	}
	reg_write(d, VIRTIO_QUEUE_NUM, QUEUE_SIZE);
	reg_write64(d, VIRTIO_QUEUE_DESC, d->page_phys + OFFSET_DESC);
	reg_write64(d, VIRTIO_QUEUE_DRIVER, d->page_phys + OFFSET_AVAIL);
	reg_write64(d, VIRTIO_QUEUE_DEVICE, d->page_phys + OFFSET_USED);
	__builtin_arm_dmb(0xb);
	reg_write(d, VIRTIO_QUEUE_READY, 1);
	reg_write(d, VIRTIO_STATUS,
	    STATUS_ACKNOWLEDGE | STATUS_DRIVER | STATUS_FEATURES_OK | STATUS_DRIVER_OK);
	return true;
}

void
hakios_virtio_blk_init(void)
{
	uint32_t enabled = 0, apk_state = 0, apk_boot = 0;
	vm_offset_t bus;
	int slot;

	if (!PE_parse_boot_argn("virtio_blk", &enabled, sizeof(enabled)) || !enabled) {
		return;
	}
	PE_parse_boot_argn("apk_state", &apk_state, sizeof(apk_state));
	PE_parse_boot_argn("apk_boot", &apk_boot, sizeof(apk_boot));
	bus = ml_io_map(VIRTIO_BUS, VIRTIO_SLOTS * VIRTIO_SLOT_SIZE);
	for (slot = 0; slot < VIRTIO_SLOTS; slot++) {
		struct blk_device probe = { .regs = bus + (vm_offset_t)slot * VIRTIO_SLOT_SIZE };
		struct blk_device *d;
		unsigned index = 0;
		uint32_t features;
		uint64_t capacity;

		if (reg_read(&probe, VIRTIO_MAGIC) != 0x74726976 ||
		    reg_read(&probe, VIRTIO_DEVICE_ID) != VIRTIO_ID_BLOCK) {
			continue;
		}
		if (reg_read(&probe, VIRTIO_VERSION) != 2) {
			printf("virtio-blk: slot %d is a legacy transport; start QEMU with "
			    "-global virtio-mmio.force-legacy=false\n", slot);
			continue;
		}
		reg_write(&probe, VIRTIO_DEVICE_FEATURES_SEL, 0);
		features = reg_read(&probe, VIRTIO_DEVICE_FEATURES);
		capacity = ((uint64_t)reg_read(&probe, VIRTIO_CONFIG + 4) << 32) |
		    reg_read(&probe, VIRTIO_CONFIG);
		if (apk_state && !(features & VIRTIO_BLK_F_RO)) {
			if (!(features & VIRTIO_BLK_F_FLUSH) || capacity != APK_STATE_SECTORS) {
				continue;
			}
			index = 1;
		}
		d = &blk_devices[index];
		if (d->ready) {
			continue;
		}
		d->regs = probe.regs;
		d->writable = index == 1;
		lck_mtx_init(&d->lock, &blk_lck_grp, LCK_ATTR_NULL);
		if (!blk_attach(d, slot)) {
			lck_mtx_destroy(&d->lock, &blk_lck_grp);
			continue;
		}
		if (blk_bmajor < 0) {
			blk_bmajor = bdevsw_add(-1, &blk_bdevsw);
			if (blk_bmajor < 0) {
				printf("virtio-blk: bdevsw_add failed\n");
				return;
			}
			blk_cmajor = cdevsw_add_with_bdev(-1, &blk_cdevsw, blk_bmajor);
			if (blk_cmajor < 0) {
				printf("virtio-blk: cdevsw_add failed\n");
				return;
			}
		}
		if (devfs_make_node(makedev(blk_bmajor, index), DEVFS_BLOCK, UID_ROOT,
		    GID_OPERATOR, 0600, "rvblk%u", index) == NULL ||
		    devfs_make_node(makedev(blk_cmajor, index), DEVFS_CHAR, UID_ROOT,
		    GID_OPERATOR, 0600, "rrvblk%u", index) == NULL) {
			printf("virtio-blk: devfs_make_node failed\n");
			return;
		}
		if (apk_boot && !d->writable && (features & VIRTIO_BLK_F_RO) != 0) {
			if (!blk_map_system_disk(d) && kmem_alloc(kernel_map, &system_cache.base, BLK_CACHE_BLOCK * BLK_CACHE_LINES,
			    KMA_KOBJECT | KMA_DATA, VM_KERN_MEMORY_IOKIT) == KERN_SUCCESS) {
				d->cache = &system_cache;
			}
			uint32_t irq = VIRTIO_SPI_ID_BASE + (uint32_t)slot;
			if (gic_v3_spi_attach(irq, false, blk_irq, d) == KERN_SUCCESS) {
				d->irq = irq;
			}
		}
		d->ready = true;
		printf("virtio-blk: /dev/rvblk%u in slot %d, %llu sectors of %u (%llu MB)\n",
		    index, slot, d->capacity, VIRTIO_BLK_SECTOR,
		    d->capacity * VIRTIO_BLK_SECTOR / (1024 * 1024));
		if (!apk_state) {
			return;
		}
	}
	if (!blk_devices[0].ready) {
		printf("virtio-blk: no system disk on the bus\n");
	}
}
