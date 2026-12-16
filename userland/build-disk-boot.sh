#!/bin/bash
set -eu
repo=$(cd "$(dirname "$0")/.." && pwd)
output=$1
root=$2
kernel=$3
guest_cpu_cap=${6:-4}
if [ -e "$root/fw/network" ] || [ -e "$root/var/root/.ssh/ssh_host_ed25519_key" ]; then
    printf '%s\n' "Build a shareable userland first with SHARE=1." >&2
    exit 1
fi
test -f "$root/sbin/init"

source "$repo/xnu-env.sh"
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
mkdir -p "$work/root/sbin" "$work/root/private" "$work/root/dev" "$work/root/system"
cp -R "$root" "$work/root/redwood"
rm -f "$work/root/redwood/LaunchDaemons/com.hakios.demo.plist" \
    "$work/root/redwood/LaunchDaemons/com.hakios.varstore.plist"
touch "$work/root/redwood/etc/quiet"
compile_static() {
    source_file=$1
    target_file=$2
    shift 2
    xnu-clang -arch arm64 -Os -static -nostdlib -ffreestanding -fno-builtin -fno-stack-protector \
        -I"$repo/userland/libmini" -Wl,-e,_start -Wl,-pagezero_size,0x100000000 \
        -o "$target_file" "$repo/userland/src/$source_file" \
        "$repo/userland/libmini/mini.c" "$repo/userland/libmini/start.S" "$@"
}
metal_args=()
if [ -n "${7:-}" ]; then
    test -z "${4:-}"
    test -f "$7/reims-graphics"
    test -f "$7/Info.plist"
    if ! grep -q '^/redwood/lib/libhakios\.media\.dylib .*mediaserverd' "$work/root/redwood/etc/inject.conf"; then
        printf '%s\n' '/redwood/lib/libhakios.media.dylib mediaserverd' >> "$work/root/redwood/etc/inject.conf"
    fi
    rm -f "$work/root/redwood/lib/libhakios.gl.dylib"
    mkdir -p "$work/root/redwood/lib/Extensions"
    cp -R "$7" "$work/root/redwood/lib/Extensions/reims-graphics.bundle"
    metal_args=(-DHAKIOS_METAL_BOARD)
fi
compile_static disk_stage0.c "$work/root/sbin/launchd" ${metal_args[@]+"${metal_args[@]}"}
compile_static init.c "$work/root/redwood/sbin/init" -DHAKIOS_APK -isysroot "$THEOS/sdks/iPhoneOS16.5.sdk" \
    -idirafter "$XNU_SRC/bsd" "$repo/userland/src/apk_network.c"
compile_static var_store.c "$work/root/redwood/bin/var_store"

dynamic_flags=(-arch arm64 -isysroot "$THEOS/sdks/iPhoneOS16.5.sdk" -Wl,-adhoc_codesign)
xnu-clang "${dynamic_flags[@]}" -O2 -o "$work/root/redwood/bin/apk_ipa" "$repo/userland/src/apk_ipa.c"
installer="$work/root/redwood/bin/apk_install"
rights="$repo/userland/src/apk_install.entitlements"
xnu-clang "${dynamic_flags[@]}" -O2 -fobjc-arc -framework Foundation -o "$installer" "$repo/userland/src/apk_install.m"
if [ "$(uname)" = Darwin ]; then
    /usr/bin/codesign -f -s - --entitlements "$rights" "$installer"
    /usr/bin/codesign --verify --strict "$installer"
else
    "${LDID:-ldid}" -S"$rights" "$installer"
fi
if [ -f "$work/root/redwood/bin/hello_dyn" ]; then
    xnu-clang "${dynamic_flags[@]}" -O1 -o "$work/root/redwood/bin/hello_dyn" "$repo/userland/src/hello_dyn.c"
fi
if [ -n "${7:-}" ] || [ -f "$work/root/redwood/lib/libhakios.media.dylib" ]; then
    xnu-clang "${dynamic_flags[@]}" ${metal_args[@]+"${metal_args[@]}"} -O2 -dynamiclib -install_name /redwood/lib/libhakios.media.dylib \
        -framework CoreFoundation -framework CoreMedia -framework CoreVideo -framework IOSurface -lobjc \
        -o "$work/root/redwood/lib/libhakios.media.dylib" "$repo/userland/src/inject_media.c" \
        "$repo/userland/src/camera_device.c" "$repo/userland/src/camera_isp.c"
fi
mcm_trace=()
if [ "${5:-}" = trace ]; then
    mcm_trace=(-DHAKIOS_MCM_TIMING "$repo/userland/src/inject_mcm.c")
fi
xnu-clang "${dynamic_flags[@]}" -DHAKIOS_APK -O1 \
    -dynamiclib -install_name /redwood/lib/libhakios.dylib -framework CoreFoundation -framework IOKit -lobjc \
    -o "$work/root/redwood/lib/libhakios.dylib" "$repo/userland/src/inject.c" ${mcm_trace[@]+"${mcm_trace[@]}"}
xnu-clang "${dynamic_flags[@]}" -O1 \
    -dynamiclib -install_name /redwood/lib/libhakios.sb.dylib -framework CoreFoundation -framework IOKit -lobjc \
    -o "$work/root/redwood/lib/libhakios.sb.dylib" "$repo/userland/src/inject_sb.c"
xnu-clang "${dynamic_flags[@]}" -idirafter "$XNU_SRC/bsd" -DHAKIOS_APK -O1 -fobjc-arc \
    -framework Foundation -framework SystemConfiguration -o "$work/root/redwood/bin/net_test" \
    "$repo/userland/src/net_test.m"
wifi_bundle="$work/root/redwood/Library/PreferenceBundles/WiFiSettings.bundle"
mkdir -p "$wifi_bundle"
xnu-clang "${dynamic_flags[@]}" -O2 -fobjc-arc -fblocks -bundle -I"$repo/xnu/files/bsd/sys" \
    -F"$THEOS/sdks/iPhoneOS16.5.sdk/System/Library/PrivateFrameworks" \
    -framework Foundation -framework UIKit -framework Preferences \
    -o "$wifi_bundle/WiFiSettings" "$repo/userland/src/apk_wifi_settings.m"
python3 - "$wifi_bundle/Info.plist" <<'PLIST'
import plistlib
import sys
with open(sys.argv[1], "wb") as output:
    plistlib.dump(dict(CFBundleIdentifier="com.apple.WiFiSettings", CFBundleExecutable="WiFiSettings",
                       CFBundleName="WiFiSettings", CFBundlePackageType="BNDL", CFBundleVersion="1"), output)
PLIST
graphics_args=
if [ -n "${4:-}" ]; then
    python3 "$repo/userland/mkvulkan.py" "$repo/userland/src/vulkan_gl.c" "$repo/userland/src/eagl_slots.txt" \
        "$4" "$work/vulkan_stubs.c" "$work/exported-gl.txt" "$repo/userland/src/eagl.c"
    python3 "$repo/userland/mkeagl.py" "$repo/userland/src/eagl_slots.txt" "$4" "$work/exported-gl.txt" \
        "$repo/userland/src/eagl.c" > "$work/eagl_gen.h"
    xnu-clang "${dynamic_flags[@]}" -DHAKIOS_APK_GPU -O2 \
        -dynamiclib -install_name /redwood/lib/libhakios.gl.dylib -I"$work" -framework CoreFoundation \
        -framework IOKit -framework IOSurface -lobjc -o "$work/root/redwood/lib/libhakios.gl.dylib" \
        "$repo/userland/src/eagl.c" "$repo/userland/src/vulkan_gl.c" "$work/vulkan_stubs.c"
    graphics_args=' gl=1 glblit=0 ca_vbl=1 apk_gpu_events=1'
fi
timing_args=
if [ "${5:-}" = trace ]; then
    timing_args=' touch_lat=1 cpuload=1000 glslow=1000 sb_sample=1 sb_cpu=1 apfs_hot=1'
    xnu-clang "${dynamic_flags[@]}" -O2 -fblocks -dynamiclib \
        -install_name /redwood/lib/libhakios.ls.dylib -framework CoreFoundation -lobjc \
        -o "$work/root/redwood/lib/libhakios.ls.dylib" "$repo/userland/src/inject_ls.c"
    printf '%s\n' '/redwood/lib/libhakios.ls.dylib lsd' >> "$work/root/redwood/etc/inject.conf"
fi
if [ "${HAKIOS_APK_LATENCY:-0}" = 1 ]; then
    timing_args="$timing_args apk_latency=1"
fi
python3 - "$work/root/redwood/LaunchDaemons" "${7:-}" <<'PY'
import plistlib
import sys
from pathlib import Path

jobs = Path(sys.argv[1])
if sys.argv[2]:
    path = jobs / "com.apple.backboardd.plist"
    job = plistlib.loads(path.read_bytes())
    job.setdefault("EnvironmentVariables", {}).setdefault("CA_DISABLE_DIRTY_REGIONS", "1")
    path.write_bytes(plistlib.dumps(job))

    path = jobs / "com.apple.mediaserverd.plist"
    if path.is_file():
        job = plistlib.loads(path.read_bytes())
    else:
        job = {
            "Label": "com.apple.mediaserverd",
            "ProgramArguments": ["/usr/sbin/mediaserverd"],
            "StandardErrorPath": "/dev/console",
            "UserName": "mobile",
            "POSIXSpawnType": "Interactive",
        }
    services = job.setdefault("MachServices", {})
    for name in ("com.apple.coremedia.admin", "com.apple.audio.SystemSoundServer-iOS",
                 "com.apple.coremedia.asset.xpc", "com.apple.coremedia.formatreader.xpc",
                 "com.apple.coremedia.remaker", "com.apple.coremedia.sandboxserver.xpc",
                 "com.apple.coremedia.player.xpc", "com.apple.coremedia.visualcontext.xpc",
                 "com.apple.coremedia.decompressionsession", "com.apple.coremedia.decompressionsession.xpc"):
        services.setdefault(name, True)
    path.write_bytes(plistlib.dumps(job))

    def widget_job(label, executable, services, **options):
        path = jobs / (label + ".plist")
        if path.exists():
            return
        job = {
            "Label": label,
            "ProgramArguments": ["/System/Library/PrivateFrameworks/" + executable],
            "MachServices": dict.fromkeys(services, True),
            "StandardErrorPath": "/dev/console",
            "UserName": "mobile",
            "EnablePressuredExit": True,
            **options,
        }
        path.write_bytes(plistlib.dumps(job))

    widget_job("com.apple.chronod", "ChronoCore.framework/Support/chronod",
               ["com.apple.chronoservices", "com.apple.chrono.widgetcenterconnection"],
               POSIXSpawnType="Interactive", ThrottleInterval=3)
    widget_job("com.apple.email.maild", "EmailDaemon.framework/maild",
               ["com.apple.email.maild"], POSIXSpawnType="Adaptive", EnableTransactions=True)
    widget_job("com.apple.weatherd", "WeatherDaemon.framework/weatherd",
               ["com.apple.weatherd.weatherkit"], ProcessType="Adaptive", EnableTransactions=True)
    widget_job("com.apple.sleepd", "SleepDaemon.framework/sleepd",
               ["com.apple.sleepd.sleepserver", "com.apple.private.alloy.sleep.classd-idswake"],
               POSIXSpawnType="Interactive", EnableTransactions=True,
               EnvironmentVariables={"OS_ACTIVITY_ENABLE_DYNAMIC": "1"})
    widget_job("com.apple.geod", "GeoServices.framework/geod",
               ["com.apple.geod", "com.apple.geod.cachedelete"], POSIXSpawnType="Adaptive",
               EnvironmentVariables={"DEFAULT_NETWORK_PRIVACY_LEVEL": "public"})
    widget_job("com.apple.navd", "MapsSupport.framework/navd",
               ["com.apple.navd", "com.apple.navd.recentLocationsService", "com.apple.navigationListener",
                "com.apple.navigationServer", "com.apple.navigationService", "com.apple.maps.virtualgarage.server",
                "com.apple.navd.routegenius"], POSIXSpawnType="Adaptive")

path = jobs / "com.hakios.wifi.plist"
job = plistlib.loads(path.read_bytes())
job["ProgramArguments"][-1] = "virtio"
job["POSIXSpawnType"] = "Interactive"
path.write_bytes(plistlib.dumps(job))

path = jobs / "com.apple.configd.plist"
if path.is_file():
    job = plistlib.loads(path.read_bytes())
else:
    job = {
        "EnableTransactions": True,
        "KeepAlive": True,
        "Label": "com.apple.configd",
        "POSIXSpawnType": "Interactive",
        "ProgramArguments": ["/usr/libexec/configd"],
        "StandardErrorPath": "/dev/console",
        "Umask": 0o22,
    }
services = job.setdefault("MachServices", {})
for name in ("configd", "configd.watchdog", "DNSConfiguration", "IPMonitorControl", "NetworkInformation"):
    services.setdefault("com.apple.SystemConfiguration." + name, True)
path.write_bytes(plistlib.dumps(job))

path = jobs / "com.apple.mobileassetd.plist"
if not path.exists():
    path.write_bytes(plistlib.dumps({
        "EnableTransactions": True,
        "Label": "com.apple.mobileassetd",
        "MachServices": {
            "com.apple.aps.mobileassetd": True,
            "com.apple.mobileasset.autoasset": True,
            "com.apple.mobileassetd": True,
            "com.apple.mobileassetd.cache-delete": True,
            "com.apple.mobileassetd.push-notifications": True,
            "com.apple.mobileassetd.v2": True,
        },
        "POSIXSpawnType": "Adaptive",
        "ProgramArguments": ["/usr/libexec/mobileassetd"],
        "StandardErrorPath": "/dev/console",
    }))

path = jobs / "com.apple.mobile.installd.plist"
if not path.exists():
    path.write_bytes(plistlib.dumps({
        "Label": "com.apple.mobile.installd",
        "ProgramArguments": ["/usr/libexec/installd"],
        "MachServices": {"com.apple.mobile.installd": True},
        "UserName": "_installd",
        "EnableTransactions": True,
        "StandardErrorPath": "/dev/console",
    }))

(jobs / "com.hakios.installer.plist").write_bytes(plistlib.dumps({
    "Label": "com.hakios.installer",
    "ProgramArguments": ["/redwood/bin/apk_install"],
    "RunAtLoad": True,
    "POSIXSpawnType": "Interactive",
    "StandardOutPath": "/dev/console",
    "StandardErrorPath": "/dev/console",
}))

for label in ("com.apple.lsd", "com.apple.mobile.installd", "com.apple.trustd"):
    path = jobs / (label + ".plist")
    if path.is_file():
        job = plistlib.loads(path.read_bytes())
        job["POSIXSpawnType"] = "Interactive"
        if label in ("com.apple.mobile.installd", "com.apple.trustd"):
            job["RunAtLoad"] = True
        path.write_bytes(plistlib.dumps(job))

priorities = {
    "com.apple.containermanagerd": -8,
    "com.apple.containermanagerd.system": -8,
    "com.apple.lsd": -6,
    "com.apple.chronod": -4,
    "com.apple.backboardd": -4,
}
for label, priority in priorities.items():
    path = jobs / (label + ".plist")
    if path.is_file():
        job = plistlib.loads(path.read_bytes())
        job["Nice"] = priority
        if label == "com.apple.chronod" and isinstance(job.get("ThrottleInterval"), str):
            job["ThrottleInterval"] = int(job["ThrottleInterval"])
        path.write_bytes(plistlib.dumps(job))

PY
python3 "$repo/tools/apfs/mkapfs.py" -z -o "$work/boot.apfs" "Bootstrap=$work/root"
python3 "$repo/xnuloader/mkpayload.py" -o "$output" "kernel=$kernel" \
    "ramdisk=$work/boot.apfs" --cmdline "serial=3 cpus=$guest_cpu_cap apk_boot=1 apk_wifi_panel=1 apk_scanout=1 fbscale=2 fb_filter=0 fb_beat=0 fb_threads=1 fbtrace=0 virtio_blk=1 virtio_input=1 virtio_sound=1 virtio_net=1 apk_state=1 var_store=1 apfs_lock_profile=0$graphics_args$timing_args"
