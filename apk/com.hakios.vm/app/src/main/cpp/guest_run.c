/* Userspace execution of xnuloader/bootstub. The image is AArch64 at
 * guest physical 0x80080000. This is the instruction stream in bootstub.bin,
 * not a reconstruction of its gpu_frame() bytes. */
#include "guest_run.h"

#include <errno.h>
#include <setjmp.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/wait.h>
#include <unistd.h>
#include <poll.h>

#define GUEST_BASE 0x80000000ull
#define GUEST_SIZE 0x4000000u
#define IMAGE_PA  0x80080000ull
#define FDT_PA    0x82000000ull
#define MBOX_PA   0x80004000ull
#define CTRL_PA   0x80028000ull
#define RING_PA   0x80100000ull
#define VIRTIO_PA 0x0a000000ull
#define VIRTIO_LEN 0x200ull
#define VIRTIO_IRQ 16u

static void build_fdt(unsigned char *out, unsigned int cap);

static char report[4096] = "客户机还没执行 bootstub";
static uint32_t guest_clear;

static sigjmp_buf native_jmp;
static volatile sig_atomic_t native_stop;
static volatile sig_atomic_t native_hvcs;
static volatile uint64_t native_fault_pc;
static volatile uint32_t native_fault_insn;
static char native_altstack[16 * 1024];

#if defined(__APPLE__)
static uint64_t
native_pc(ucontext_t *uc)
{
	return uc->uc_mcontext->__ss.__pc;
}

static void
native_set_pc(ucontext_t *uc, uint64_t pc)
{
	uc->uc_mcontext->__ss.__pc = pc;
}

static uint64_t
native_reg(ucontext_t *uc, int n, int sp)
{
	if (n == 31) {
		return sp ? uc->uc_mcontext->__ss.__sp : 0;
	}
	if (n == 30) {
		return uc->uc_mcontext->__ss.__lr;
	}
	if (n == 29) {
		return uc->uc_mcontext->__ss.__fp;
	}
	return uc->uc_mcontext->__ss.__x[n];
}

static void
native_set_reg(ucontext_t *uc, int n, uint64_t v, int sp)
{
	if (n == 31) {
		if (sp) {
			uc->uc_mcontext->__ss.__sp = v;
		}
		return;
	}
	if (n == 30) {
		uc->uc_mcontext->__ss.__lr = v;
	} else if (n == 29) {
		uc->uc_mcontext->__ss.__fp = v;
	} else {
		uc->uc_mcontext->__ss.__x[n] = v;
	}
}
#else
static uint64_t
native_pc(ucontext_t *uc)
{
	return uc->uc_mcontext.pc;
}

static void
native_set_pc(ucontext_t *uc, uint64_t pc)
{
	uc->uc_mcontext.pc = pc;
}

static uint64_t
native_reg(ucontext_t *uc, int n, int sp)
{
	if (n == 31) {
		return sp ? uc->uc_mcontext.sp : 0;
	}
	return uc->uc_mcontext.regs[n];
}

static void
native_set_reg(ucontext_t *uc, int n, uint64_t v, int sp)
{
	if (n == 31) {
		if (sp) {
			uc->uc_mcontext.sp = v;
		}
		return;
	}
	uc->uc_mcontext.regs[n] = v;
}
#endif

static void
native_poke(uint64_t addr, uint64_t val, int n)
{
	uintptr_t page = (uintptr_t)addr & ~(uintptr_t)0xfff;
	int image = page >= IMAGE_PA && page < IMAGE_PA + 0x10000;

	if (image) {
		mprotect((void *)page, 0x1000, PROT_READ | PROT_WRITE);
	}
	memcpy((void *)(uintptr_t)addr, &val, (size_t)n);
	if (image) {
		mprotect((void *)page, 0x1000, PROT_READ | PROT_EXEC);
	}
}

/* The faulting instruction is a store into an executable page. Do the
 * write from the handler and skip the instruction. */
static int
emulate_store(ucontext_t *uc, uint32_t insn)
{
	int rn = (int)((insn >> 5) & 31u);
	int rt = (int)(insn & 31u);
	unsigned size = (insn >> 30) & 3u;

	if (((insn >> 27) & 7u) == 7u && ((insn >> 26) & 1u) == 0u &&
	    ((insn >> 22) & 3u) == 0u) {
		unsigned top = (insn >> 24) & 3u;
		uint64_t base = native_reg(uc, rn, 1);
		uint64_t addr = base;
		int bytes = 1 << size;
		int wb = 0;
		uint64_t off = 0;

		if (top == 1) {
			addr = base + (((insn >> 10) & 0xfffu) << size);
		} else if (top == 0 && ((insn >> 21) & 1u) == 0) {
			int32_t imm9 = (int32_t)((insn >> 12) & 0x1ffu);
			unsigned kind = (insn >> 10) & 3u;
			if (imm9 & 0x100) {
				imm9 |= (int32_t)~0x1ff;
			}
			off = (uint64_t)(int64_t)imm9;
			if (kind == 0) {
				addr = base + off;
			} else if (kind == 1) {
				wb = 1;
			} else if (kind == 3) {
				addr = base + off;
				wb = 2;
			} else {
				return 0;
			}
		} else if (top == 0) {
			int rm = (int)((insn >> 16) & 31u);
			uint64_t idx = native_reg(uc, rm, 0);
			if (((insn >> 13) & 7u) == 2) {
				idx &= 0xffffffffu;
			}
			if ((insn >> 12) & 1u) {
				idx <<= size;
			}
			addr = base + idx;
		} else {
			return 0;
		}
		native_poke(addr, native_reg(uc, rt, 0), bytes);
		if (wb == 1) {
			native_set_reg(uc, rn, base + off, 1);
		} else if (wb == 2) {
			native_set_reg(uc, rn, addr, 1);
		}
		return 1;
	}
	if ((insn & 0x3c000000u) == 0x28000000u && ((insn >> 22) & 1u) == 0) {
		unsigned opc = (insn >> 30) & 3u;
		unsigned mode = (insn >> 23) & 7u;
		int scale = (opc >= 2) ? 8 : 4;
		int32_t imm7 = (int32_t)((insn >> 15) & 0x7fu);
		int rt2 = (int)((insn >> 10) & 31u);
		uint64_t base = native_reg(uc, rn, 1);
		uint64_t addr;
		if (imm7 & 0x40) {
			imm7 |= (int32_t)~0x7f;
		}
		addr = (mode == 1) ? base : base + (uint64_t)((int64_t)imm7 * scale);
		native_poke(addr, native_reg(uc, rt, 0), scale);
		native_poke(addr + (uint64_t)scale, native_reg(uc, rt2, 0), scale);
		if (mode == 1 || mode == 3) {
			native_set_reg(uc, rn, base + (uint64_t)((int64_t)imm7 * scale), 1);
		}
		return mode == 1 || mode == 2 || mode == 3;
	}
	return 0;
}

static void
on_guest_signal(int sig, siginfo_t *info, void *ctx)
{
	ucontext_t *uc = ctx;
	uint64_t pc = native_pc(uc);
	uint32_t insn = 0;

	(void)sig;
	(void)info;
	if (pc >= GUEST_BASE && pc + 4 <= GUEST_BASE + GUEST_SIZE) {
		insn = *(volatile uint32_t *)(uintptr_t)pc;
	}
	if (info != NULL && info->si_addr != NULL &&
	    (uintptr_t)info->si_addr != (uintptr_t)pc &&
	    emulate_store(uc, insn)) {
		native_set_pc(uc, pc + 4);
		return;
	}
	if ((insn & 0xffe0001fu) == 0xd4000002u) {
		uint32_t status = *(volatile uint32_t *)(uintptr_t)(MBOX_PA + 4);
		uint32_t prod = *(volatile uint32_t *)(uintptr_t)(CTRL_PA + 8);

		native_hvcs++;
		if (prod >= 64) {
			*(volatile uint32_t *)(uintptr_t)(CTRL_PA + 16) = 1;
		}
		if (status == 3) {
			native_stop = 1;
			siglongjmp(native_jmp, 1);
		}
		native_set_pc(uc, pc + 4);
		return;
	}
	native_stop = 2;
	native_fault_pc = pc;
	native_fault_insn = insn;
	siglongjmp(native_jmp, 1);
}

static void
guest_enter(void)
{
	register uint64_t x0 asm("x0") = FDT_PA;
	register uint64_t x1 asm("x1") = IMAGE_PA;

	asm volatile("br x1" : : "r"(x0), "r"(x1) : "memory");
	__builtin_unreachable();
}

struct native_out {
	int32_t code;
	int32_t err;
	int32_t hvcs;
	uint32_t fault_pc;
	uint32_t fault_insn;
	uint32_t magic;
	uint32_t status;
	uint32_t length;
	uint32_t prod;
	uint32_t op;
	uint32_t bytes;
	uint32_t width;
	uint32_t height;
	uint32_t clear;
	char text[400];
};

static void
child_run(const unsigned char *image, size_t image_len, int out_fd)
{
	struct native_out out;
	stack_t alt;
	struct sigaction sa;
	void *mem;
	unsigned char *ram;

	memset(&out, 0, sizeof(out));
	mem = mmap((void *)(uintptr_t)GUEST_BASE, GUEST_SIZE,
	    PROT_READ | PROT_WRITE,
	    MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED, -1, 0);
	if (mem == MAP_FAILED) {
		out.code = 2;
		out.err = errno;
		(void)write(out_fd, &out, sizeof(out));
		_exit(2);
	}
	ram = mem;
	memcpy(ram + (IMAGE_PA - GUEST_BASE), image, image_len);
	build_fdt(ram + (FDT_PA - GUEST_BASE), 4096);
	/* The image is fetched as code. Data around it stays writable. */
	if (mprotect(ram + (IMAGE_PA - GUEST_BASE), 0x10000,
		PROT_READ | PROT_EXEC) != 0) {
		out.code = 2;
		out.err = errno;
		(void)write(out_fd, &out, sizeof(out));
		_exit(2);
	}

	memset(&alt, 0, sizeof(alt));
	alt.ss_sp = native_altstack;
	alt.ss_size = sizeof(native_altstack);
	sigaltstack(&alt, NULL);
	memset(&sa, 0, sizeof(sa));
	sa.sa_sigaction = on_guest_signal;
	sa.sa_flags = SA_SIGINFO | SA_ONSTACK;
	sigemptyset(&sa.sa_mask);
	sigaction(SIGILL, &sa, NULL);
	sigaction(SIGSEGV, &sa, NULL);
	sigaction(SIGBUS, &sa, NULL);

	if (sigsetjmp(native_jmp, 1) == 0) {
		guest_enter();
	}
	out.code = native_stop == 1 ? 0 : 1;
	out.hvcs = native_hvcs;
	out.fault_pc = (uint32_t)native_fault_pc;
	out.fault_insn = native_fault_insn;
	out.magic = *(volatile uint32_t *)(uintptr_t)MBOX_PA;
	out.status = *(volatile uint32_t *)(uintptr_t)(MBOX_PA + 4);
	out.length = *(volatile uint32_t *)(uintptr_t)(MBOX_PA + 8);
	out.prod = *(volatile uint32_t *)(uintptr_t)(CTRL_PA + 8);
	out.op = *(volatile uint32_t *)(uintptr_t)RING_PA;
	out.bytes = *(volatile uint32_t *)(uintptr_t)(RING_PA + 4);
	out.width = *(volatile uint32_t *)(uintptr_t)(RING_PA + 20);
	out.height = *(volatile uint32_t *)(uintptr_t)(RING_PA + 24);
	out.clear = *(volatile uint32_t *)(uintptr_t)(RING_PA + 36);
	if (out.length > sizeof(out.text) - 1) {
		out.length = sizeof(out.text) - 1;
	}
	memcpy(out.text, (void *)(uintptr_t)(MBOX_PA + 12), out.length);
	(void)write(out_fd, &out, sizeof(out));
	_exit(0);
}

/* Run the image on this CPU. Privileged ops trap; the rest is native code. */
static int
try_native(const unsigned char *image, size_t image_len)
{
	int pipes[2];
	pid_t pid;
	struct native_out out;
	struct pollfd pfd;
	ssize_t n;
	int status = 0;

	if (pipe(pipes) != 0) {
		return -1;
	}
	pid = fork();
	if (pid < 0) {
		close(pipes[0]);
		close(pipes[1]);
		return -1;
	}
	if (pid == 0) {
		close(pipes[0]);
		child_run(image, image_len, pipes[1]);
	}
	close(pipes[1]);
	pfd.fd = pipes[0];
	pfd.events = POLLIN;
	if (poll(&pfd, 1, 2000) <= 0) {
		kill(pid, SIGKILL);
		waitpid(pid, &status, 0);
		close(pipes[0]);
		snprintf(report, sizeof(report), "原生执行没有在时限内返回");
		return -1;
	}
	n = read(pipes[0], &out, sizeof(out));
	close(pipes[0]);
	waitpid(pid, &status, 0);
	if (n != (ssize_t)sizeof(out)) {
		return -1;
	}
	if (out.code == 2) {
		snprintf(report, sizeof(report),
		    "原生映射 0x80000000 被拒绝，errno %d。解释执行接上。", out.err);
		return -1;
	}
	if (out.code != 0 || out.magic != 0x42545348u || out.clear != 0xFF3366CCu) {
		snprintf(report, sizeof(report),
		    "原生执行中断 pc %#x 指令 %#x code %d。解释执行接上。",
		    out.fault_pc, out.fault_insn, out.code);
		return -1;
	}
	guest_clear = out.clear;
	snprintf(report, sizeof(report),
	    "bootstub 在这颗 CPU 上原生执行到 halt。HVC %d。信箱 magic %#x 状态 %u 长度 %u。prod %u op %u bytes %u %ux%u clear %#x。\n%s",
	    out.hvcs, out.magic, out.status, out.length, out.prod, out.op, out.bytes,
	    out.width, out.height, out.clear, out.text);
	return 0;
}

static void
put_be32(unsigned char *p, unsigned int v)
{
	p[0] = (unsigned char)(v >> 24);
	p[1] = (unsigned char)(v >> 16);
	p[2] = (unsigned char)(v >> 8);
	p[3] = (unsigned char)v;
}

static void
put_be64(unsigned char *p, unsigned long long v)
{
	put_be32(p, (unsigned int)(v >> 32));
	put_be32(p + 4, (unsigned int)v);
}

static unsigned int
align4(unsigned int n)
{
	return (n + 3u) & ~3u;
}

/* Same tree HVF hands the stub, plus the virtio-mmio bus the kernel probes. */
static void
build_fdt(unsigned char *out, unsigned int cap)
{
	unsigned char strings[32];
	unsigned char body[320];
	unsigned int soff = 0;
	unsigned int boff = 0;
	unsigned int name_reg;
	unsigned int name_irq;
	unsigned int totalsize;
	unsigned int off_strings;
	unsigned int off_struct = 56; /* header + empty mem_rsvmap */
	const char *vnode = "virtio@a000000";

	memset(strings, 0, sizeof(strings));
	memset(body, 0, sizeof(body));
	name_reg = soff;
	memcpy(strings + soff, "reg", 4);
	soff += 4;
	name_irq = soff;
	memcpy(strings + soff, "interrupts", 11);
	soff += 12;

	put_be32(body + boff, 1);
	boff += 8; /* empty root name */
	put_be32(body + boff, 1);
	boff += 4;
	memcpy(body + boff, "memory", 7);
	boff += align4(7);
	put_be32(body + boff, 3);
	boff += 4;
	put_be32(body + boff, 16);
	put_be32(body + boff + 4, name_reg);
	boff += 8;
	put_be64(body + boff, GUEST_BASE);
	put_be64(body + boff + 8, GUEST_SIZE);
	boff += 16;
	put_be32(body + boff, 2);
	boff += 4;

	put_be32(body + boff, 1);
	boff += 4;
	memcpy(body + boff, vnode, 16);
	boff += 16;
	put_be32(body + boff, 3);
	boff += 4;
	put_be32(body + boff, 16);
	put_be32(body + boff + 4, name_reg);
	boff += 8;
	put_be64(body + boff, VIRTIO_PA);
	put_be64(body + boff + 8, VIRTIO_LEN);
	boff += 16;
	put_be32(body + boff, 3);
	boff += 4;
	put_be32(body + boff, 12);
	put_be32(body + boff + 4, name_irq);
	boff += 8;
	put_be32(body + boff, 0);
	put_be32(body + boff + 4, VIRTIO_IRQ);
	put_be32(body + boff + 8, 1);
	boff += 12;
	put_be32(body + boff, 2);
	boff += 4;
	put_be32(body + boff, 2);
	boff += 4;
	put_be32(body + boff, 9);
	boff += 4;

	off_strings = off_struct + boff;
	totalsize = off_strings + soff;
	if (totalsize > cap) {
		return;
	}
	memset(out, 0, cap);
	put_be32(out + 0, 0xd00dfeedu);
	put_be32(out + 4, totalsize);
	put_be32(out + 8, off_struct);
	put_be32(out + 12, off_strings);
	put_be32(out + 16, 40);
	put_be32(out + 20, 17);
	put_be32(out + 24, 16);
	put_be32(out + 32, soff);
	put_be32(out + 36, boff);
	memcpy(out + off_struct, body, boff);
	memcpy(out + off_strings, strings, soff);
}

const char *
hakios_guest_report(void)
{
	return report;
}

uint32_t
hakios_guest_clear(void)
{
	return guest_clear;
}

struct cpu {
	uint64_t x[31];
	uint64_t sp;
	uint64_t pc;
	uint8_t *mem;
	int n, z, c, v;
	int steps;
	int hvcs;
	int unknown;
	uint32_t bad;
};

static int
in_mem(uint64_t addr, int n)
{
	return addr >= GUEST_BASE && n > 0 && addr + (uint64_t)n <= GUEST_BASE + GUEST_SIZE;
}

static uint64_t
mrd(struct cpu *cpu, uint64_t addr, int n)
{
	uint64_t v = 0;

	if (!in_mem(addr, n)) {
		cpu->unknown = 2;
		cpu->bad = (uint32_t)addr;
		return 0;
	}
	memcpy(&v, cpu->mem + (addr - GUEST_BASE), (size_t)n);
	return v;
}

static void
mwr(struct cpu *cpu, uint64_t addr, uint64_t v, int n)
{
	if (!in_mem(addr, n)) {
		cpu->unknown = 2;
		cpu->bad = (uint32_t)addr;
		return;
	}
	memcpy(cpu->mem + (addr - GUEST_BASE), &v, (size_t)n);
}

static uint64_t
rreg(struct cpu *cpu, int n, int sf, int sp)
{
	uint64_t v = (n == 31) ? (sp ? cpu->sp : 0) : cpu->x[n];

	return sf ? v : (uint32_t)v;
}

static void
wreg(struct cpu *cpu, int d, uint64_t v, int sf, int sp)
{
	if (d == 31) {
		if (sp) {
			cpu->sp = v;
		}
		return;
	}
	cpu->x[d] = sf ? v : (uint32_t)v;
}

static int
cond_ok(struct cpu *cpu, unsigned cond)
{
	int n = cpu->n, z = cpu->z, c = cpu->c, v = cpu->v;

	switch (cond & 0xfu) {
	case 0: return z;
	case 1: return !z;
	case 2: return c;
	case 3: return !c;
	case 4: return n;
	case 5: return !n;
	case 6: return v;
	case 7: return !v;
	case 8: return c && !z;
	case 9: return !c || z;
	case 10: return n == v;
	case 11: return n != v;
	case 12: return !z && n == v;
	case 13: return z || n != v;
	default: return 1;
	}
}

static int
bitmasks(unsigned immN, unsigned imms, unsigned immr, int logical,
    uint64_t *wmask, uint64_t *tmask)
{
	unsigned combined = ((immN & 1u) << 6) | ((~imms) & 0x3fu);
	int len, levels, s, r, esize, d, i;
	uint64_t welem, telem, w = 0, t = 0, elem_mask;

	if (combined == 0) {
		return 0;
	}
	len = 31 - __builtin_clz(combined);
	if (len < 1) {
		return 0;
	}
	levels = (1 << len) - 1;
	if (logical && (int)(imms & (unsigned)levels) == levels) {
		return 0;
	}
	s = (int)(imms & (unsigned)levels);
	r = (int)(immr & (unsigned)levels);
	esize = 1 << len;
	d = (s - r) & levels;
	welem = (s >= 63) ? ~0ull : ((1ull << (s + 1)) - 1);
	telem = (d >= 63) ? ~0ull : ((1ull << (d + 1)) - 1);
	elem_mask = (esize == 64) ? ~0ull : ((1ull << esize) - 1);
	welem &= elem_mask;
	telem &= elem_mask;
	if (r != 0) {
		welem = ((welem >> r) | (welem << (esize - r))) & elem_mask;
	}
	for (i = 0; i < 64; i += esize) {
		w |= welem << i;
		t |= telem << i;
	}
	*wmask = w;
	if (tmask != NULL) {
		*tmask = t;
	}
	return 1;
}

static uint64_t
ror_bits(uint64_t v, unsigned amt, int bits)
{
	uint64_t mask = (bits == 64) ? ~0ull : ((1ull << bits) - 1);

	v &= mask;
	amt &= (unsigned)(bits - 1);
	if (amt == 0) {
		return v;
	}
	return ((v >> amt) | (v << (bits - (int)amt))) & mask;
}

static void
flags_add(struct cpu *cpu, uint64_t a, uint64_t b, int bits, int is_sub)
{
	uint64_t mask = (bits == 64) ? ~0ull : 0xffffffffu;
	uint64_t sign = 1ull << (bits - 1);
	uint64_t r;

	a &= mask;
	b &= mask;
	if (is_sub) {
		r = (a - b) & mask;
		cpu->c = a >= b;
		cpu->v = ((a ^ b) & (a ^ r) & sign) != 0;
	} else {
		r = (a + b) & mask;
		cpu->c = bits == 64 ? a > ~b : (a + b) > mask;
		cpu->v = ((~(a ^ b)) & (a ^ r) & sign) != 0;
	}
	cpu->n = (r & sign) != 0;
	cpu->z = r == 0;
}

static void
on_hvc(struct cpu *cpu)
{
	uint32_t prod = (uint32_t)mrd(cpu, CTRL_PA + 8, 4);
	uint32_t status = (uint32_t)mrd(cpu, MBOX_PA + 4, 4);

	cpu->hvcs++;
	if (prod >= 64) {
		mwr(cpu, CTRL_PA + 16, 1, 4);
	}
	if (status == 3) {
		cpu->unknown = 3;
	}
}

static int
step(struct cpu *cpu)
{
	uint32_t w = (uint32_t)mrd(cpu, cpu->pc, 4);
	uint64_t pc = cpu->pc;
	uint64_t next = pc + 4;
	int sf, op, sbit, rd, rn, rm;

	if (cpu->unknown == 2) {
		return 0;
	}
	sf = (int)(w >> 31);
	rd = (int)(w & 31u);
	rn = (int)((w >> 5) & 31u);
	rm = (int)((w >> 16) & 31u);

	if ((w & 0xfc000000u) == 0x14000000u || (w & 0xfc000000u) == 0x94000000u) {
		int32_t imm = (int32_t)(w & 0x03ffffffu);
		if (imm & 0x02000000) {
			imm |= (int32_t)~0x03ffffff;
		}
		if (w & 0x80000000u) {
			cpu->x[30] = next;
		}
		next = pc + ((int64_t)imm << 2);
	} else if ((w & 0xff000010u) == 0x54000000u) {
		int32_t imm = (int32_t)((w >> 5) & 0x7ffffu);
		if (imm & 0x40000) {
			imm |= (int32_t)~0x7ffff;
		}
		if (cond_ok(cpu, w & 0xfu)) {
			next = pc + ((int64_t)imm << 2);
		}
	} else if ((w & 0x7f000000u) == 0x34000000u || (w & 0x7f000000u) == 0x35000000u) {
		int32_t imm = (int32_t)((w >> 5) & 0x7ffffu);
		uint64_t v = rreg(cpu, rd, sf, 0);
		if (imm & 0x40000) {
			imm |= (int32_t)~0x7ffff;
		}
		if ((w & 0x01000000u) ? (v != 0) : (v == 0)) {
			next = pc + ((int64_t)imm << 2);
		}
	} else if ((w & 0xffe0001fu) == 0xd4000002u) {
		on_hvc(cpu);
		if (cpu->unknown == 3) {
			cpu->pc = next;
			return 0;
		}
	} else if ((w & 0xfffffc1fu) == 0xd65f0000u) {
		next = rreg(cpu, rn, 1, 0);
	} else if ((w & 0xfffff01fu) == 0xd503201fu) {
		/* NOP, WFI, and the other hints. */
	} else if ((w & 0x1f000000u) == 0x10000000u) {
		uint32_t immhi = (w >> 5) & 0x7ffffu;
		uint32_t immlo = (w >> 29) & 3u;
		int64_t imm = (int64_t)((immhi << 2) | immlo);
		uint64_t base = pc;
		if (imm & (1 << 20)) {
			imm -= (1 << 21);
		}
		if (sf) {
			base &= ~0xfffull;
			imm <<= 12;
		}
		wreg(cpu, rd, (uint64_t)((int64_t)base + imm), 1, 0);
	} else if ((w & 0x1f800000u) == 0x12800000u) {
		unsigned opc = (w >> 29) & 3u;
		unsigned hw = (w >> 21) & 3u;
		unsigned imm16 = (w >> 5) & 0xffffu;
		unsigned shift = hw * 16u;
		uint64_t imm = (uint64_t)imm16 << shift;
		uint64_t cur = rreg(cpu, rd, 1, 0);
		uint64_t mask = 0xffffull << shift;
		if (opc == 0) {
			imm = ~imm;
		} else if (opc == 3) {
			imm = (cur & ~mask) | imm;
		} else if (opc != 2) {
			cpu->unknown = 1;
			cpu->bad = w;
			return 0;
		}
		wreg(cpu, rd, imm, sf, 0);
	} else if ((w & 0x1f000000u) == 0x11000000u) {
		op = (int)((w >> 30) & 1u);
		sbit = (int)((w >> 29) & 1u);
		uint64_t imm = (w >> 10) & 0xfffu;
		uint64_t a, b, r;
		if ((w >> 22) & 1u) {
			imm <<= 12;
		}
		a = rreg(cpu, rn, sf, 1);
		b = sf ? imm : (uint32_t)imm;
		if (op) {
			r = a - b;
		} else {
			r = a + b;
		}
		if (sbit) {
			flags_add(cpu, a, b, sf ? 64 : 32, op);
		}
		wreg(cpu, rd, r, sf, !sbit);
	} else if ((w & 0x1f800000u) == 0x12000000u) {
		unsigned opc = (w >> 29) & 3u;
		unsigned immN = (w >> 22) & 1u;
		unsigned immr = (w >> 16) & 0x3fu;
		unsigned imms = (w >> 10) & 0x3fu;
		uint64_t mask, a, r;
		if (!bitmasks(immN, imms, immr, 1, &mask, NULL)) {
			cpu->unknown = 1;
			cpu->bad = w;
			return 0;
		}
		if (!sf) {
			mask &= 0xffffffffu;
		}
		a = rreg(cpu, rn, sf, 0);
		if (opc == 0) {
			r = a & mask;
		} else if (opc == 1) {
			r = a | mask;
		} else if (opc == 2) {
			r = a ^ mask;
		} else {
			r = a & mask;
			cpu->n = sf ? (int)(r >> 63) : (int)((r >> 31) & 1u);
			cpu->z = r == 0;
			cpu->c = 0;
			cpu->v = 0;
		}
		wreg(cpu, rd, r, sf, 0);
	} else if ((w & 0x1f000000u) == 0x0a000000u) {
		unsigned opc = (w >> 29) & 3u;
		unsigned shift = (w >> 22) & 3u;
		unsigned amt = (w >> 10) & 0x3fu;
		uint64_t a = rreg(cpu, rn, sf, 0);
		uint64_t b = rreg(cpu, rm, sf, 0);
		uint64_t r;
		int bits = sf ? 64 : 32;
		if (amt != 0) {
			if (shift == 0) {
				b = (b << amt) & ((bits == 64) ? ~0ull : 0xffffffffu);
			} else if (shift == 1) {
				b >>= amt;
			} else if (shift == 2) {
				if (sf) {
					b = (uint64_t)((int64_t)b >> amt);
				} else {
					b = (uint32_t)((int32_t)b >> amt);
				}
			} else {
				b = ror_bits(b, amt, bits);
			}
		}
		if (opc == 0) {
			r = a & b;
		} else if (opc == 1) {
			r = a | b;
		} else if (opc == 2) {
			r = a ^ b;
		} else {
			r = a & b;
			cpu->n = (int)((r >> (bits - 1)) & 1u);
			cpu->z = (r & ((bits == 64) ? ~0ull : 0xffffffffu)) == 0;
			cpu->c = 0;
			cpu->v = 0;
		}
		wreg(cpu, rd, r, sf, 0);
	} else if ((w & 0x1f200000u) == 0x0b000000u) {
		unsigned shift = (w >> 22) & 3u;
		unsigned amt = (w >> 10) & 0x3fu;
		uint64_t a = rreg(cpu, rn, sf, 0);
		uint64_t b = rreg(cpu, rm, sf, 0);
		op = (int)((w >> 30) & 1u);
		sbit = (int)((w >> 29) & 1u);
		if (shift == 0) {
			b <<= amt;
		} else if (shift == 1) {
			b >>= amt;
		} else if (sf) {
			b = (uint64_t)((int64_t)b >> amt);
		} else {
			b = (uint32_t)((int32_t)(uint32_t)b >> amt);
		}
		if (!sf) {
			b &= 0xffffffffu;
		}
		if (sbit) {
			flags_add(cpu, a, b, sf ? 64 : 32, op);
		}
		wreg(cpu, rd, op ? a - b : a + b, sf, 0);
	} else if ((w & 0x7fe00000u) == 0x5ac00000u) {
		unsigned opcode = (w >> 10) & 0x3fu;
		uint64_t v = rreg(cpu, rn, 1, 0);
		if (opcode == 2) {
			uint32_t lo = (uint32_t)v;
			uint32_t hi = (uint32_t)(v >> 32);
			lo = __builtin_bswap32(lo);
			hi = __builtin_bswap32(hi);
			v = sf ? ((uint64_t)lo | ((uint64_t)hi << 32)) : lo;
		} else if (opcode == 3 && sf) {
			v = __builtin_bswap64(v);
		} else {
			cpu->unknown = 1;
			cpu->bad = w;
			return 0;
		}
		wreg(cpu, rd, v, sf, 0);
	} else if ((w & 0x7fe00000u) == 0x1ac00000u) {
		unsigned opcode = (w >> 10) & 0x3fu;
		uint64_t a = rreg(cpu, rn, sf, 0);
		unsigned amt = (unsigned)rreg(cpu, rm, sf, 0);
		int bits = sf ? 64 : 32;
		amt &= (unsigned)(bits - 1);
		if (opcode == 8) {
			a <<= amt;
		} else if (opcode == 9) {
			a >>= amt;
		} else if (opcode == 10) {
			a = sf ? (uint64_t)((int64_t)a >> amt) : (uint32_t)((int32_t)a >> amt);
		} else if (opcode == 11) {
			a = ror_bits(a, amt, bits);
		} else {
			cpu->unknown = 1;
			cpu->bad = w;
			return 0;
		}
		wreg(cpu, rd, a, sf, 0);
	} else if ((w & 0x3fe00000u) == 0x1a800000u) {
		unsigned cond = (w >> 12) & 0xfu;
		unsigned op2 = (w >> 10) & 3u;
		uint64_t a = rreg(cpu, rn, sf, 0);
		uint64_t b = rreg(cpu, rm, sf, 0);
		int take = cond_ok(cpu, cond);
		uint64_t r;
		if (op2 == 0) {
			r = take ? a : b;
		} else if (op2 == 1) {
			r = take ? a : b + 1;
		} else if (op2 == 2) {
			r = take ? a : ~b;
		} else {
			r = take ? a : (uint64_t)(-(int64_t)b);
		}
		wreg(cpu, rd, r, sf, 0);
	} else if ((w & 0x1f800000u) == 0x13000000u) {
		unsigned opc = (w >> 29) & 3u;
		unsigned immN = (w >> 22) & 1u;
		unsigned immr = (w >> 16) & 0x3fu;
		unsigned imms = (w >> 10) & 0x3fu;
		int bits = sf ? 64 : 32;
		uint64_t src = rreg(cpu, rn, sf, 0);
		uint64_t wmask, tmask, bot, result;
		if (opc == 3 || !bitmasks(immN, imms, immr, 0, &wmask, &tmask)) {
			cpu->unknown = 1;
			cpu->bad = w;
			return 0;
		}
		if (!sf) {
			wmask &= 0xffffffffu;
			tmask &= 0xffffffffu;
		}
		bot = ror_bits(src, immr & (unsigned)(bits - 1), bits);
		if (opc == 0) {
			uint64_t signbits = (src >> (bits - 1)) ? ~0ull : 0;
			result = (signbits & ~tmask) | (bot & wmask);
		} else if (opc == 2) {
			result = bot & wmask;
		} else {
			uint64_t dst = rreg(cpu, rd, sf, 0);
			result = (dst & ~tmask) | (bot & wmask);
		}
		wreg(cpu, rd, result, sf, 0);
	} else if (((w >> 27) & 7u) == 7u && ((w >> 26) & 1u) == 0u) {
		unsigned size = (w >> 30) & 3u;
		unsigned opc = (w >> 22) & 3u;
		unsigned top = (w >> 24) & 3u;
		int bytes = 1 << size;
		uint64_t base = rreg(cpu, rn, 1, 1);
		uint64_t addr = base;
		uint64_t off = 0;
		int writeback = 0;
		int sign = 0;
		if (top == 1) {
			addr = base + (((w >> 10) & 0xfffu) << size);
		} else if (top == 0) {
			unsigned kind = (w >> 10) & 3u;
			unsigned regform = (w >> 21) & 1u;
			if (regform && kind == 2) {
				unsigned option = (w >> 13) & 7u;
				unsigned sh = (w >> 12) & 1u;
				uint64_t idx = rreg(cpu, rm, 1, 0);
				if (option == 2) {
					idx &= 0xffffffffu;
				}
				if (sh) {
					idx <<= size;
				}
				addr = base + idx;
			} else if (!regform && (kind == 0 || kind == 1 || kind == 3)) {
				int32_t imm9 = (int32_t)((w >> 12) & 0x1ffu);
				if (imm9 & 0x100) {
					imm9 |= (int32_t)~0x1ff;
				}
				off = (uint64_t)(int64_t)imm9;
				if (kind == 0) {
					addr = base + off;
				} else if (kind == 1) {
					writeback = 1;
				} else {
					addr = base + off;
					writeback = 2;
				}
			} else {
				cpu->unknown = 1;
				cpu->bad = w;
				return 0;
			}
		} else {
			cpu->unknown = 1;
			cpu->bad = w;
			return 0;
		}
		if (opc == 0) {
			uint64_t data = rreg(cpu, rd, bytes == 8, 0);
			mwr(cpu, addr, data, bytes);
		} else {
			uint64_t data;
			if (opc == 2 && size == 3) {
				cpu->unknown = 1;
				cpu->bad = w;
				return 0;
			}
			if (opc == 2) {
				sign = 1;
				bytes = 1 << size;
			}
			data = mrd(cpu, addr, bytes);
			if (sign && bytes < 8 && (data & (1ull << (bytes * 8 - 1)))) {
				data |= ~((1ull << (bytes * 8)) - 1);
			}
			wreg(cpu, rd, data, sign || bytes == 8, 0);
		}
		if (writeback == 1) {
			wreg(cpu, rn, rreg(cpu, rn, 1, 1) + off, 1, 1);
		} else if (writeback == 2) {
			wreg(cpu, rn, addr, 1, 1);
		}
	} else if ((w & 0x3c000000u) == 0x28000000u) {
		unsigned opc = (w >> 30) & 3u;
		unsigned mode = (w >> 23) & 7u;
		unsigned load = (w >> 22) & 1u;
		int scale = (opc >= 2) ? 8 : 4;
		int32_t imm7 = (int32_t)((w >> 15) & 0x7fu);
		int rt2 = (int)((w >> 10) & 31u);
		uint64_t base, addr, off;
		if (imm7 & 0x40) {
			imm7 |= (int32_t)~0x7f;
		}
		off = (uint64_t)((int64_t)imm7 * scale);
		base = rreg(cpu, rn, 1, 1);
		addr = (mode == 1) ? base : base + off;
		if (load) {
			wreg(cpu, rd, mrd(cpu, addr, scale), scale == 8, 0);
			wreg(cpu, rt2, mrd(cpu, addr + (uint64_t)scale, scale), scale == 8, 0);
		} else {
			mwr(cpu, addr, rreg(cpu, rd, scale == 8, 0), scale);
			mwr(cpu, addr + (uint64_t)scale, rreg(cpu, rt2, scale == 8, 0), scale);
		}
		if (mode == 1) {
			wreg(cpu, rn, base + off, 1, 1);
		} else if (mode == 3) {
			wreg(cpu, rn, addr, 1, 1);
		} else if (mode != 2) {
			cpu->unknown = 1;
			cpu->bad = w;
			return 0;
		}
	} else {
		cpu->unknown = 1;
		cpu->bad = w;
		return 0;
	}
	cpu->pc = next;
	cpu->steps++;
	return cpu->unknown == 0;
}

static void
finish_report(struct cpu *cpu, const char *why)
{
	uint32_t magic = (uint32_t)mrd(cpu, MBOX_PA, 4);
	uint32_t status = (uint32_t)mrd(cpu, MBOX_PA + 4, 4);
	uint32_t length = (uint32_t)mrd(cpu, MBOX_PA + 8, 4);
	uint32_t prod = (uint32_t)mrd(cpu, CTRL_PA + 8, 4);
	uint32_t op = (uint32_t)mrd(cpu, RING_PA, 4);
	uint32_t bytes = (uint32_t)mrd(cpu, RING_PA + 4, 4);
	uint32_t width = (uint32_t)mrd(cpu, RING_PA + 20, 4);
	uint32_t height = (uint32_t)mrd(cpu, RING_PA + 24, 4);
	uint32_t clear = (uint32_t)mrd(cpu, RING_PA + 36, 4);
	char text[512];
	unsigned n;

	if (length > 400) {
		length = 400;
	}
	memset(text, 0, sizeof(text));
	if (in_mem(MBOX_PA + 12, (int)length)) {
		memcpy(text, cpu->mem + (MBOX_PA + 12 - GUEST_BASE), length);
	}
	for (n = 0; n < length; n++) {
		if (text[n] == 0) {
			break;
		}
		if ((unsigned char)text[n] < 0x20 && text[n] != '\n') {
			text[n] = '.';
		}
	}
	text[n] = 0;
	if (magic == 0x42545348u && status == 3 && op == 1 && bytes == 24 &&
	    width == 64 && height == 64 && clear == 0xFF3366CCu && prod == 64) {
		guest_clear = clear;
	}
	snprintf(report, sizeof(report),
	    "%s。步数 %d，HVC %d，pc %#llx。信箱 magic %#x 状态 %u 长度 %u。prod %u op %u bytes %u %ux%u clear %#x。\n%s",
	    why, cpu->steps, cpu->hvcs, (unsigned long long)cpu->pc, magic, status, length,
	    prod, op, bytes, width, height, clear, text);
}

int
hakios_guest_run(const char *path)
{
	static const char *fallback[] = {
		"/data/user/0/com.hakios.vm/files/bootstub.bin",
		"/data/data/com.hakios.vm/files/bootstub.bin",
		NULL
	};
	const char *used = path;
	FILE *fp = NULL;
	struct cpu cpu;
	long sz;
	int i;

	guest_clear = 0;
	if (used != NULL) {
		fp = fopen(used, "rb");
	}
	if (fp == NULL) {
		for (i = 0; fallback[i] != NULL; i++) {
			fp = fopen(fallback[i], "rb");
			if (fp != NULL) {
				used = fallback[i];
				break;
			}
		}
	}
	if (fp == NULL) {
		snprintf(report, sizeof(report), "找不到 bootstub.bin");
		return -1;
	}
	if (fseek(fp, 0, SEEK_END) != 0) {
		fclose(fp);
		snprintf(report, sizeof(report), "bootstub.bin 长度读不出来");
		return -1;
	}
	sz = ftell(fp);
	rewind(fp);
	if (sz < 64 || sz > 1024 * 1024) {
		fclose(fp);
		snprintf(report, sizeof(report), "bootstub.bin 长度 %ld 不对", sz);
		return -1;
	}
	memset(&cpu, 0, sizeof(cpu));
	cpu.mem = calloc(1, GUEST_SIZE);
	if (cpu.mem == NULL || fread(cpu.mem + (IMAGE_PA - GUEST_BASE), 1, (size_t)sz, fp) != (size_t)sz) {
		free(cpu.mem);
		fclose(fp);
		snprintf(report, sizeof(report), "bootstub.bin 读入失败");
		return -1;
	}
	fclose(fp);
	if (try_native(cpu.mem + (IMAGE_PA - GUEST_BASE), (size_t)sz) == 0) {
		free(cpu.mem);
		return 0;
	}
	char native_fail[400];
	snprintf(native_fail, sizeof(native_fail), "%s", report);
	build_fdt(cpu.mem + (FDT_PA - GUEST_BASE), 4096);
	cpu.x[0] = FDT_PA;
	cpu.pc = IMAGE_PA;
	cpu.z = 1;
	for (i = 0; i < 200000 && step(&cpu); i++) {
	}
	if (cpu.unknown == 3) {
		finish_report(&cpu, "解释执行到 halt");
	} else if (cpu.unknown == 2) {
		snprintf(report, sizeof(report),
		    "bootstub 访存越界 pc %#llx 地址 %#x，步数 %d",
		    (unsigned long long)cpu.pc, cpu.bad, cpu.steps);
	} else if (cpu.unknown == 1) {
		snprintf(report, sizeof(report),
		    "bootstub 未知指令 pc %#llx 编码 %#x，步数 %d",
		    (unsigned long long)cpu.pc, cpu.bad, cpu.steps);
	} else {
		finish_report(&cpu, "bootstub 步数用尽");
	}
	if (native_fail[0] != 0) {
		char merged[4096];
		snprintf(merged, sizeof(merged), "%s\n%s", native_fail, report);
		snprintf(report, sizeof(report), "%s", merged);
	}
	free(cpu.mem);
	return guest_clear == 0xFF3366CCu ? 0 : -1;
}

#ifdef HAKIOS_GUEST_TEST
int
main(int argc, char **argv)
{
	const char *path = argc > 1 ? argv[1] : NULL;
	int rc = hakios_guest_run(path);

	printf("rc %d clear %#x\n%s\n", rc, guest_clear, report);
	if (rc != 0 || strstr(report, "memory 0x0000000080000000") == NULL ||
	    strstr(report, "virtio 0x000000000a000000") == NULL ||
	    strstr(report, "phys 0x0000000080000000") == NULL) {
		return 1;
	}
	return 0;
}
#endif
