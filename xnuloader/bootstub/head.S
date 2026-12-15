/*
 * Linux ARM64 Image header, then the jump into C.
 * crosvm places this file at a 2 MB-aligned base plus text_offset (0x80000),
 * which is guest physical 0x80080000. x0 holds the FDT.
 */
.section .text.head, "ax"
.global _start
_start:
	b	1f
	.long	0
	.quad	0x80000                 /* text_offset: 2 MB base + this */
	.quad	0x20000                 /* image_size, larger than this stub */
	.quad	0
	.quad	0
	.quad	0
	.quad	0
	.long	0x644d5241              /* "ARM\x64" */
	.long	0
1:
	mov	x1, #0x80020000         /* below the image, above the mailbox */
	mov	sp, x1
#if defined(__APPLE__)
	bl	_bootstub_main
#else
	bl	bootstub_main
#endif
2:
	wfi
	b	2b
