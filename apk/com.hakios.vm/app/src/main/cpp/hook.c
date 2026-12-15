/* The virt APEX execl's a virtmgr that this image does not have. nativeSpawn
 * only needs one byte on --ready-fd. The binder RPC server stays in this
 * process: a forked child of a multithreaded app cannot safely start
 * libbinder. The client setup is pointed at that server. */
#include "guest_run.h"

#include <android/binder_ibinder.h>
#include <android/binder_parcel.h>
#include <android/binder_status.h>
#include <android/log.h>
#include <dlfcn.h>
#include <errno.h>
#include <link.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <unistd.h>

#define LOG(...) __android_log_print(ANDROID_LOG_INFO, "hakios-virtmgr", __VA_ARGS__)

#define EXCL_GOT 0x8278u
#define SETUP_GOT 0x8290u

#define TX_CREATE_VM 1u
#define TX_ALLOC_ID 2u
#define TX_INIT_PART 3u
#define TX_IDSIG 4u
#define TX_DEBUG_VMS 5u
#define TX_DEVICES 6u
#define TX_OS_LIST 7u
#define TX_FEATURE 8u
#define TX_TEST_ATTEST 9u
#define TX_REMOTE 10u
#define TX_UPDATABLE 11u
#define TX_REMOVE 12u
#define TX_CLAIM 13u

#define VM_CID 1u
#define VM_STATE 2u
#define VM_CALLBACK 3u
#define VM_START 4u
#define VM_STOP 5u
#define VM_TRIM 6u
#define VM_VSOCK 7u

#define STATE_NOT_STARTED 0
#define STATE_STARTED 2
#define STATE_FINISHED 4

static const char tag_svc[] = "svc";
static const char tag_vm[] = "vm";

static int vm_state = STATE_NOT_STARTED;
static int client_fd = -1;
static void *(*real_setup)(void *, int);
static AIBinder *vm_binder;
static int hook_ready;

static void *
binder_create(void *args)
{
	return args;
}

static void
binder_destroy(void *user)
{
	(void)user;
}

static binder_status_t
reply_ok(AParcel *out)
{
	AStatus *ok = AStatus_newOk();
	binder_status_t st = AParcel_writeStatusHeader(out, ok);

	AStatus_delete(ok);
	return st;
}

static binder_status_t
reply_bool(AParcel *out, int value)
{
	binder_status_t st = reply_ok(out);

	if (st != STATUS_OK) {
		return st;
	}
	return AParcel_writeBool(out, value);
}

static binder_status_t
reply_i32(AParcel *out, int32_t value)
{
	binder_status_t st = reply_ok(out);

	if (st != STATUS_OK) {
		return st;
	}
	return AParcel_writeInt32(out, value);
}

static binder_status_t
svc_transact(uint32_t code, const AParcel *in, AParcel *out)
{
	(void)in;
	switch (code) {
	case TX_CREATE_VM: {
		binder_status_t st = reply_ok(out);
		if (st != STATUS_OK) {
			return st;
		}
		st = AParcel_writeStrongBinder(out, vm_binder);
		LOG("createVm %d", (int)st);
		return st;
	}
	case TX_ALLOC_ID: {
		int8_t id[64];
		binder_status_t st;
		memset(id, 0x11, sizeof(id));
		st = reply_ok(out);
		if (st != STATUS_OK) {
			return st;
		}
		return AParcel_writeByteArray(out, id, 64);
	}
	case TX_INIT_PART:
	case TX_IDSIG:
	case TX_TEST_ATTEST:
	case TX_REMOVE:
	case TX_CLAIM:
		return reply_ok(out);
	case TX_DEBUG_VMS:
	case TX_DEVICES:
	case TX_OS_LIST:
		return reply_i32(out, 0);
	case TX_FEATURE:
	case TX_REMOTE:
	case TX_UPDATABLE:
		return reply_bool(out, 0);
	default:
		LOG("svc unknown %u", code);
		return STATUS_UNKNOWN_TRANSACTION;
	}
}

static binder_status_t
vm_transact(uint32_t code, const AParcel *in, AParcel *out)
{
	switch (code) {
	case VM_CID:
		return reply_i32(out, 3);
	case VM_STATE:
		return reply_i32(out, vm_state);
	case VM_CALLBACK: {
		AIBinder *cb = NULL;
		if (in != NULL) {
			AParcel_readStrongBinder(in, &cb);
		}
		LOG("callback %p", (void *)cb);
		if (cb != NULL) {
			AIBinder_decStrong(cb);
		}
		return reply_ok(out);
	}
	case VM_START:
		vm_state = STATE_STARTED;
		LOG("start %d", hakios_guest_run(NULL));
		LOG("%s", hakios_guest_report());
		return reply_ok(out);
	case VM_STOP:
		vm_state = STATE_FINISHED;
		return reply_ok(out);
	case VM_TRIM:
		return reply_ok(out);
	case VM_VSOCK:
		return reply_i32(out, -1);
	default:
		LOG("vm unknown %u", code);
		return STATUS_UNKNOWN_TRANSACTION;
	}
}

static binder_status_t
binder_transact(AIBinder *binder, transaction_code_t code, const AParcel *in, AParcel *out)
{
	const char *tag = AIBinder_getUserData(binder);

	LOG("transact %s %u", tag != NULL ? tag : "?", (unsigned)code);
	if (tag == tag_vm) {
		return vm_transact(code, in, out);
	}
	return svc_transact(code, in, out);
}

static int
dec_arg(const char *s)
{
	int n = 0;

	if (s == NULL) {
		return -1;
	}
	while (*s >= '0' && *s <= '9') {
		n = n * 10 + (*s - '0');
		s++;
	}
	return n;
}

static int
hooked_execl(const char *path, const char *arg0, ...)
{
	va_list ap;
	const char *prev = arg0;
	const char *arg;
	int ready = -1;
	char byte = 1;

	if (path == NULL || strstr(path, "virtmgr") == NULL) {
		errno = ENOENT;
		return -1;
	}
	va_start(ap, arg0);
	while ((arg = va_arg(ap, const char *)) != NULL) {
		if (prev != NULL && strcmp(prev, "--ready-fd") == 0) {
			ready = dec_arg(arg);
		}
		prev = arg;
	}
	va_end(ap);
	if (ready >= 0) {
		(void)write(ready, &byte, 1);
	}
	_exit(0);
}

static void *
hooked_setup(void *session, int fd)
{
	int use = client_fd >= 0 ? dup(client_fd) : fd;

	/* fd is owned by a ParcelFileDescriptor. close() here trips fdsan. */
	LOG("setup spawn %d use %d", fd, use);
	return real_setup(session, use);
}

static unsigned long
find_lib(const char *name)
{
	FILE *maps = fopen("/proc/self/maps", "r");
	char line[320];
	unsigned long found = 0;

	if (maps == NULL) {
		return 0;
	}
	while (fgets(line, sizeof(line), maps) != NULL) {
		unsigned long start, off;

		if (strstr(line, name) == NULL) {
			continue;
		}
		if (sscanf(line, "%lx-%*lx %*s %lx", &start, &off) == 2 && off == 0) {
			found = start;
			break;
		}
	}
	fclose(maps);
	return found;
}

static int
patch_got(unsigned long base, unsigned long off, void *fn, void **save)
{
	void **slot = (void **)(base + off);
	uintptr_t page = (uintptr_t)slot & ~(uintptr_t)0xfff;

	if (mprotect((void *)page, 0x1000, PROT_READ | PROT_WRITE) != 0) {
		LOG("mprotect %#lx %s", base + off, strerror(errno));
		return 0;
	}
	if (save != NULL && *save == NULL) {
		*save = *slot;
	}
	*slot = fn;
	mprotect((void *)page, 0x1000, PROT_READ);
	return 1;
}

static int
start_server(unsigned long rpc_base)
{
	void *(*new_server)(AIBinder *, int) = (void *(*)(AIBinder *, int))(rpc_base + 0x4458);
	void (*start)(void *) = (void (*)(void *))(rpc_base + 0x4b44);
	void (*set_modes)(void *, const int *, size_t) =
	    (void (*)(void *, const int *, size_t))(rpc_base + 0x482c);
	AIBinder_Class *svc_class;
	AIBinder_Class *vm_class;
	AIBinder *svc;
	void *server;
	int sv[2];
	int modes[1];

	if (socketpair(AF_UNIX, SOCK_STREAM, 0, sv) != 0) {
		LOG("socketpair %s", strerror(errno));
		return 0;
	}
	svc_class = AIBinder_Class_define(
	    "android.system.virtualizationservice.IVirtualizationService",
	    binder_create, binder_destroy, binder_transact);
	vm_class = AIBinder_Class_define(
	    "android.system.virtualizationservice.IVirtualMachine",
	    binder_create, binder_destroy, binder_transact);
	svc = AIBinder_new(svc_class, (void *)tag_svc);
	vm_binder = AIBinder_new(vm_class, (void *)tag_vm);
	if (svc == NULL || vm_binder == NULL) {
		LOG("binder new failed");
		close(sv[0]);
		close(sv[1]);
		return 0;
	}
	server = new_server(svc, sv[0]);
	LOG("server %p", server);
	if (server == NULL) {
		close(sv[1]);
		return 0;
	}
	modes[0] = 1;
	set_modes(server, modes, 1);
	start(server);
	client_fd = sv[1];
	return 1;
}

int
hakios_hook_virtmgr(void)
{
	unsigned long jni;
	unsigned long rpc;
	int execl_ok = 0;
	int setup_ok = 0;

	if (hook_ready) {
		return 1;
	}
	dlopen("libvirtualizationservice_jni.so", RTLD_NOW);
	jni = find_lib("libvirtualizationservice_jni.so");
	rpc = find_lib("libbinder_rpc_unstable.so");
	LOG("jni %#lx rpc %#lx", jni, rpc);
	if (jni == 0 || rpc == 0 || !start_server(rpc)) {
		return 0;
	}
	execl_ok = patch_got(jni, EXCL_GOT, (void *)hooked_execl, NULL);
	setup_ok = patch_got(jni, SETUP_GOT, (void *)hooked_setup, (void **)&real_setup);
	LOG("patched execl %d setup %d real %p client %d", execl_ok, setup_ok,
	    (void *)real_setup, client_fd);
	hook_ready = execl_ok && setup_ok && real_setup != NULL;
	return hook_ready;
}

void
hakios_set_lib_dir(const char *dir)
{
	(void)dir;
}
