#define main var_store_main
#define pread store_read
#define pwrite store_write
#define errno store_errno
#define lstat tree_stat
#define open tree_open
#define close tree_close
#define getdirentries tree_entries
#define listxattr tree_attrs
#include "var_store.c"
#undef main
extern void exit(int);

static uint8_t media[SLOTS][BLOCK + BUFFER];
static uint8_t scratch[BUFFER];
static int step, fail_step;
static off_t bad_read = -1;
int store_errno;

static void
check(int condition, int line)
{
	if (!condition) {
		printf("var_store test failed at line %d\n", line);
		exit(1);
	}
}

#define CHECK(x) check((x), __LINE__)

int tree_stat(const char *name, struct stat *st)
{
	memset(st, 0, sizeof(*st));
	st->st_mode = strcmp(name, ROOT) == 0 ? S_IFDIR : S_IFREG;
	return 0;
}

int tree_open(const char *name, int flags, int mode) { return 7; }
int tree_close(int file) { return 0; }
ssize_t tree_attrs(const char *name, char *data, size_t n, int options) { return 0; }

ssize_t
tree_entries(int file, void *data, size_t n, off_t *position)
{
	if (*position) return 0;
	struct dirent entry = { .d_reclen = sizeof(entry), .d_name = "test" };
	CHECK(n >= sizeof(entry));
	memcpy(data, &entry, sizeof(entry));
	*position = sizeof(entry);
	return sizeof(entry);
}

static uint8_t *
address(off_t where, size_t count)
{
	for (int i = 0; i < SLOTS; i++) {
		off_t offset = where - slot_at(i);
		if (offset >= 0 && offset + count <= sizeof(media[i])) return media[i] + offset;
	}
	__builtin_trap();
}

ssize_t
store_read(int file, void *out, size_t count, off_t where)
{
	if (where == bad_read) return -1;
	memcpy(out, address(where, count), count);
	return count;
}

ssize_t
store_write(int file, const void *data, size_t count, off_t where)
{
	if (++step == fail_step) return -1;
	memcpy(address(where, count), data, count);
	return count;
}

long
mini_syscall(long number, long a, long b, long c, long d, long e, long f)
{
	CHECK(number == SYS_ioctl && b == DISK_FLUSH);
	return ++step == fail_step ? -1 : 0;
}

static void
seed(int slot, uint64_t generation, int corrupt)
{
	struct entry e = { .kind = ENT_FILE };
	struct head h = { .version = HEAD_VERSION, .slot = slot, .generation = generation,
	    .entries = 1, .bytes = sizeof(e), .crc = crc_add(0xffffffffu, &e, sizeof(e)) ^ 0xffffffffu };
	memcpy(h.magic, HEAD_MAGIC, sizeof(h.magic));
	h.head_crc = head_checksum(&h);
	memcpy(media[slot], &h, sizeof(h));
	e.uid = corrupt;
	memcpy(media[slot] + BLOCK, &e, sizeof(e));
}

static void
interrupted(int good, int failure)
{
	uint8_t before[BLOCK * 2];
	struct head h;
	int other = 1 - good;
	seed(good, 8, 0);
	seed(other, 9, 1);
	memcpy(before, media[good], sizeof(before));
	step = 0;
	fail_step = failure;
	CHECK(save() == !failure);
	CHECK(memcmp(media[good], before, sizeof(before)) == 0);
	CHECK(step == (failure ? failure : 6));
	CHECK(read_head(good, &h) && h.generation == 8 && pass(&h, 0));
	if (!failure || failure == 6) {
		CHECK(read_head(other, &h) && h.generation == 9 && pass(&h, 0));
	} else if (failure > 1) {
		CHECK(!read_head(other, &h));
	}
}

int
main(void)
{
	static _Alignas(uint64_t) uint8_t link_memory[LINKS * sizeof(*links)];
	links = (void *)link_memory;
	buffer = scratch;
	apk_store = 1;
	crc_init();
	for (int slot = 0; slot < SLOTS; slot++) {
		for (int failure = 0; failure <= 6; failure++) interrupted(slot, failure);
		for (int body = 0; body <= 1; body++) {
			seed(0, 3, 0);
			seed(1, 4, slot == 0);
			bad_read = slot_at(slot) + body * BLOCK;
			step = fail_step = 0;
			CHECK(!save() && step == 0);
			bad_read = -1;
		}
	}
	seed(0, 1, 1);
	seed(1, 2, 1);
	CHECK(!save() && step == 0);
	seed(0, UINT64_MAX, 0);
	CHECK(!save() && step == 0);
	memset(media, 0, sizeof(media));
	for (int i = 0; i < 3; i++) {
		struct head h;
		CHECK(save());
		CHECK(read_head(i % 2, &h) && h.generation == (uint64_t)i + 1 && pass(&h, 0));
	}
	puts("Verified both slot orders, all write and flush failures, read errors and rotation");
	return 0;
}
