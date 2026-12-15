ENTRY(_start)
SECTIONS
{
	. = 0x80080000;
	.text : {
		*(.text.head)
		*(.text .text.*)
	}
	.rodata : { *(.rodata .rodata.*) }
	.data : { *(.data .data.*) }
	.bss : {
		*(.bss .bss.*)
		*(COMMON)
	}
	. = ALIGN(16);
	_image_end = .;
}
