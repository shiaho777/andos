/* Shared with tools/hvf-boot. The stub writes this before it yields.
 * Physical address is inside the guest RAM window, below the image. */
#ifndef HAKIOS_BOOTSTUB_MAILBOX_H
#define HAKIOS_BOOTSTUB_MAILBOX_H

#define BOOTSTUB_MAILBOX_PA   0x80004000ULL
#define BOOTSTUB_LOG_MAX      4080u

#define BOOTSTUB_MAGIC        0x42545348u   /* 'HSTB' little endian */
#define BOOTSTUB_STATUS_ENTER 1u
#define BOOTSTUB_STATUS_FDT   2u
#define BOOTSTUB_STATUS_HALT  3u

struct bootstub_mailbox {
	volatile unsigned int magic;
	volatile unsigned int status;
	volatile unsigned int length;
	char text[BOOTSTUB_LOG_MAX];
};

#endif
