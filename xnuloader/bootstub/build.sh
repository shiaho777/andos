#!/bin/bash
# Build the Linux-bootable stub as a raw image.
# Output: /tmp/hakios-bootstub/bootstub.bin (and bootstub.elf when the ELF link works).
set -euo pipefail
# Prefer the Xcode clang. A Swiftly shim earlier in PATH can fail to start.
export PATH="/usr/bin:/Applications/Xcode.app/Contents/Developer/Toolchains/XcodeDefault.xctoolchain/usr/bin:$PATH"
cd "$(dirname "$0")"
OUT=${OUT:-/tmp/hakios-bootstub}
mkdir -p "$OUT"
CC=${BOOTSTUB_CC:-clang}
SOURCE=${BOOTSTUB_SOURCE:-main.c}

CFLAGS=(-ffreestanding -fno-builtin -fno-stack-protector -fno-asynchronous-unwind-tables
	-mgeneral-regs-only -mstrict-align -fno-pic -mno-outline-atomics -nostdlib -O2 -Wall -Wextra)

if "$CC" -target aarch64-linux-gnu -c -o "$OUT/probe.o" head.S >/dev/null 2>&1; then
	rm -f "$OUT/probe.o"
	"$CC" -target aarch64-linux-gnu "${CFLAGS[@]}" -c -o "$OUT/head.o" head.S
	"$CC" -target aarch64-linux-gnu "${CFLAGS[@]}" -c -o "$OUT/main.o" "$SOURCE"
	if [ -n "${BOOTSTUB_LD:-}" ] || [ -x /opt/homebrew/bin/ld.lld ]; then
		"${BOOTSTUB_LD:-/opt/homebrew/bin/ld.lld}" -T "$PWD/link.ld" --nostdlib -o "$OUT/bootstub.elf" \
			"$OUT/head.o" "$OUT/main.o"
	else
		"$CC" -target aarch64-linux-gnu -nostdlib -fuse-ld=lld \
			-Wl,-T,"$PWD/link.ld" -o "$OUT/bootstub.elf" "$OUT/head.o" "$OUT/main.o"
	fi
	python3 - "$OUT/bootstub.elf" "$OUT/bootstub.bin" <<'PY'
import struct, sys
data = open(sys.argv[1], "rb").read()
if data[:4] != b"\x7fELF":
    raise SystemExit("not an ELF")
e_phoff = struct.unpack_from("<Q", data, 32)[0]
e_phentsize, e_phnum = struct.unpack_from("<HH", data, 54)
loads = []
for i in range(e_phnum):
    off = e_phoff + i * e_phentsize
    p_type, _, p_offset, p_vaddr, _, p_filesz, p_memsz, _ = struct.unpack_from("<IIQQQQQQ", data, off)
    if p_type == 1 and p_memsz:
        loads.append((p_vaddr, p_offset, p_filesz, p_memsz))
if not loads:
    raise SystemExit("no PT_LOAD")
base = min(v for v, _, _, _ in loads)
end = max(v + m for v, _, _, m in loads)
image = bytearray(end - base)
for vaddr, fileoff, filesz, _ in loads:
    image[vaddr - base:vaddr - base + filesz] = data[fileoff:fileoff + filesz]
if image[:4] == b"" or (image[3] >> 2) != 5:
    raise SystemExit("extracted image does not start with a branch")
open(sys.argv[2], "wb").write(image)
print(sys.argv[2], len(image), "entry", hex(base))
PY
	exit 0
fi

# Apple clang: Mach-O, then keep the __TEXT segment, which starts at _start.
"$CC" -arch arm64 "${CFLAGS[@]}" -c -o "$OUT/head.o" head.S
"$CC" -arch arm64 "${CFLAGS[@]}" -c -o "$OUT/main.o" "$SOURCE"
ld -static -arch arm64 -e _start -segaddr __TEXT 0x80080000 -segaddr __DATA 0x800a0000 \
	-o "$OUT/bootstub.macho" "$OUT/head.o" "$OUT/main.o"
python3 - "$OUT/bootstub.macho" "$OUT/bootstub.bin" <<'PY'
import struct, sys
data = open(sys.argv[1], "rb").read()
magic, _, _, _, ncmds, sizeofcmds, _, _ = struct.unpack_from("<8I", data, 0)
if magic != 0xFEEDFACF:
    raise SystemExit("not a 64-bit mach-o")
off = 32
blob = None
vmaddr = None
end = off + sizeofcmds
while off < end:
    cmd, cmdsize = struct.unpack_from("<II", data, off)
    if cmd == 0x19:  # LC_SEGMENT_64
        name = data[off + 8:off + 24].split(b"\0", 1)[0]
        addr, vmsize, fileoff, filesize = struct.unpack_from("<QQQQ", data, off + 24)
        if name == b"__TEXT":
            blob = data[fileoff:fileoff + filesize]
            vmaddr = addr
    off += cmdsize
if blob is None or vmaddr != 0x80080000:
    raise SystemExit("TEXT segment is not the stub at 0x80080000")
# Drop a Mach-O header if the segment file image starts with one.
if blob[:4] == b"\xcf\xfa\xed\xfe":
    raise SystemExit("TEXT segment contains the Mach-O header; _start is not at offset 0")
open(sys.argv[2], "wb").write(blob)
print(sys.argv[2], len(blob))
PY
