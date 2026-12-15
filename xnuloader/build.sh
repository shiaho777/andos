#!/bin/bash
# Build the XNU loader as a freestanding AArch64 UEFI application.
set -e
cd "$(dirname "$0")"
# the iPhone's identity for XNU, from the device tree of the builder's own IPSW (not in the repository)
[ -f identity.h ] || ./mkidentity.sh

loader_output=${HAKIOS_LOADER_OUT:-loader.efi}
loader_object=${HAKIOS_LOADER_OBJ:-loader.obj}
loader_flags=()
if [ "${HAKIOS_APK_RAMFB:-0}" = 1 ]; then
  loader_flags+=(-DHAKIOS_RAMFB_WIDTH=563 -DHAKIOS_RAMFB_HEIGHT=1218 -DHAKIOS_RAMFB_PADDING=8)
  loader_flags+=(-DPAYLOAD_BASE=0xC8000000ULL)
fi
"${HAKIOS_LOADER_CC:-clang}" --target=aarch64-unknown-windows -ffreestanding -fno-builtin -fno-stack-protector -fshort-wchar \
  -mgeneral-regs-only -O1 -Wall -Wextra -Wno-unused-parameter "${loader_flags[@]}" -c loader.c -o "$loader_object"
# /base: UEFI loads an image at its preferred address when that is free. The PE default (0x140000000)
# is in the middle of the phone's largest block of RAM, which XNU needs in one piece.
"${HAKIOS_LOADER_LD:-lld-link}" /subsystem:efi_application /entry:efi_main /nodefaultlib /base:0xA1000000 "/out:$loader_output" "$loader_object"
ls -la "$loader_output"
