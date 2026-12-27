#!/bin/bash
# Host-side runner for the boot stub. The binary is ad-hoc signed with the
# hypervisor entitlement; output stays in /tmp.
set -euo pipefail
export PATH="/usr/bin:/Applications/Xcode.app/Contents/Developer/Toolchains/XcodeDefault.xctoolchain/usr/bin:$PATH"
cd "$(dirname "$0")"
OUT=${OUT:-/tmp/andos-hvf-boot}
mkdir -p "$OUT"
vulkan=${HVF_VULKAN:-auto}
if [[ $vulkan == auto ]]; then
	vulkan=0
	if [[ -f /opt/homebrew/include/vulkan/vulkan.h && -f /opt/homebrew/lib/libvulkan.dylib ]]; then
		vulkan=1
	fi
fi
clang -arch arm64 -O2 -Wall -Wextra -o "$OUT/hvf_boot" hvf_boot.c \
	-framework Hypervisor
case "$vulkan" in
	1) clang -arch arm64 -O2 -Wall -Wextra -DANDOS_HVF_VULKAN -DANDOS_ES2SPIRV="\"$PWD/es2spirv.py\"" \
		-o "$OUT/xnu_boot" xnu_boot.c vk_host.c \
		-framework Hypervisor -I/opt/homebrew/include -L/opt/homebrew/lib -lvulkan ;;
	0) clang -arch arm64 -O2 -Wall -Wextra -o "$OUT/xnu_boot" xnu_boot.c -framework Hypervisor ;;
	*) echo 'HVF_VULKAN must be auto, 0 or 1' >&2; exit 2 ;;
esac
codesign --sign - --force --entitlements entitlements.plist "$OUT/hvf_boot"
codesign --sign - --force --entitlements entitlements.plist "$OUT/xnu_boot"
echo "$OUT/hvf_boot"
echo "$OUT/xnu_boot"
