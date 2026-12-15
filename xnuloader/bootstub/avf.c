#include <stdint.h>

#define FDT_MAGIC 0xd00dfeedu
#define FDT_BEGIN_NODE 1u
#define FDT_END_NODE 2u
#define FDT_PROP 3u
#define FDT_NOP 4u
#define UART_TX_READY 0x20u

static uint32_t
read_be32(const uint8_t *value)
{
	return (uint32_t)value[0] << 24 | (uint32_t)value[1] << 16 |
	    (uint32_t)value[2] << 8 | value[3];
}

static int
property_is(const uint8_t *value, const uint8_t *end, const char *name)
{
	while (value < end && *name != '\0') {
		if (*value++ != (uint8_t)*name++) {
			return 0;
		}
	}
	return value < end && *value == '\0' && *name == '\0';
}

static uintptr_t
find_uart(const uint8_t *fdt)
{
	if (fdt == 0 || read_be32(fdt) != FDT_MAGIC) {
		return 0;
	}

	uint32_t total = read_be32(fdt + 4);
	uint32_t structure = read_be32(fdt + 8);
	uint32_t strings = read_be32(fdt + 12);
	uint32_t strings_size = read_be32(fdt + 32);
	uint32_t structure_size = read_be32(fdt + 36);
	if (total < 40 || structure < 40 || structure > total ||
	    structure_size > total - structure || strings > total ||
	    strings_size > total - strings || (structure & 3u) != 0) {
		return 0;
	}

	const uint8_t *cursor = fdt + structure;
	const uint8_t *end = cursor + structure_size;
	const uint8_t *names = fdt + strings;
	const uint8_t *names_end = names + strings_size;
	unsigned depth = 0;
	uintptr_t base = 0;
	int is_uart = 0;

	while (end - cursor >= 4) {
		uint32_t token = read_be32(cursor);
		cursor += 4;
		switch (token) {
		case FDT_BEGIN_NODE:
			depth++;
			if (depth == 2) {
				base = 0;
				is_uart = 0;
			}
			const uint8_t *node_name = cursor;
			while (cursor < end && *cursor != '\0') {
				cursor++;
			}
			if (cursor == end) {
				return 0;
			}
			uintptr_t name_length = (uintptr_t)(cursor - node_name);
			uintptr_t skip = 4 - (name_length & 3u);
			if (skip > (uintptr_t)(end - cursor)) {
				return 0;
			}
			cursor += skip;
			break;
		case FDT_END_NODE:
			if (depth == 2 && is_uart && base != 0) {
				return base;
			}
			if (depth == 0) {
				return 0;
			}
			depth--;
			break;
		case FDT_PROP: {
			if (end - cursor < 8) {
				return 0;
			}
			uint32_t length = read_be32(cursor);
			uint32_t name_offset = read_be32(cursor + 4);
			cursor += 8;
			uint64_t padded = ((uint64_t)length + 3u) & ~3ull;
			if (padded > (uint64_t)(end - cursor) || name_offset >= strings_size) {
				return 0;
			}
			if (depth == 2 && property_is(names + name_offset, names_end, "compatible")) {
				is_uart = property_is(cursor, cursor + length, "ns16550a");
			} else if (depth == 2 && length >= 16 &&
			    property_is(names + name_offset, names_end, "reg") &&
			    read_be32(cursor + 12) >= 8) {
				base = (uintptr_t)read_be32(cursor) << 32 | read_be32(cursor + 4);
			}
			cursor += padded;
			break;
		}
		case FDT_NOP:
			break;
		default:
			return 0;
		}
	}
	return 0;
}

void
bootstub_main(uintptr_t fdt)
{
	volatile uint8_t *uart = (volatile uint8_t *)find_uart((const uint8_t *)fdt);
	if (uart == 0) {
		return;
	}

	const char *message = "HAKIOS_AVF_BOOTSTUB_READY\r\n";
	while (*message != '\0') {
		unsigned attempts = 0;
		while ((uart[5] & UART_TX_READY) == 0) {
			if (++attempts == 1000000) {
				return;
			}
		}
		uart[0] = (uint8_t)*message++;
	}
}
