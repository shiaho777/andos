import argparse
from pathlib import Path
import shlex
import subprocess
import sys
import uuid

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[1]
PACKAGE = "com.hakios.desktop"


def available_mib(df):
    lines = df.splitlines()
    row = lines[-1].split() if lines else []
    if len(row) < 6 or not row[3].isdigit():
        raise RuntimeError("Missing available /data blocks")
    return int(row[3]) / 1024


def expanded_size(volume, root):
    seen = set()
    pending = [root]
    total = 0
    while pending:
        directory = pending.pop()
        if directory in seen:
            raise ValueError("Duplicate APFS directory")
        seen.add(directory)
        for _, child, kind in volume.dir_entries(directory):
            if kind == 4:
                pending.append(child)
            elif kind == 8:
                total += (volume.inode(child).size + 4095) // 4096 * 4096
    return total


def check_space(image, reserve, shell):
    from stage import build
    disk = build.apfs.Container(image)
    try:
        size = expanded_size(disk.volumes()[0], build.apfs.ROOT_DIR_INO_NUM)
    finally:
        disk.close()
    free = available_mib(shell("df -k /data", True))
    required = (size + 2**20 - 1) // 2**20 + reserve
    if free < required:
        raise SystemExit(f"Android /data has {free:.0f} MiB, need {required} MiB including {reserve} MiB reserve")


def install(args):
    adb = ["adb", "-s", args.serial]

    def shell(command, capture=False):
        return subprocess.run([*adb, "shell", "-T", command], text=True, check=True,
                              stdout=subprocess.PIPE if capture else None).stdout

    def private(command):
        return shlex.join(["run-as", PACKAGE, "sh", "-ec", command])

    if "arm64-v8a" not in shell("getprop ro.product.cpu.abilist", True).strip().split(","):
        raise RuntimeError("Desktop requires Android arm64")
    if not args.image.is_file() or not args.jobs.is_dir():
        raise FileNotFoundError("Supply system.apfs and the prepared LaunchDaemons folder")
    if not args.update and not args.registry.is_dir():
        raise FileNotFoundError("Supply the registry root for the first install")
    installed = ('test -f files/setup-by-script; test -f files/disks/disk0s1; '
                 'test ! -L files/root; test "$(cat files/root/.hakios16)" = 20F66; '
                 'grep -qx machine=iPhone10,3 files/root/System/Library/Caches/idroid/identity')
    if args.update:
        shell(private(installed))
        if not (args.work / "services").is_dir() and shell(private(
                "if test -f files/root/usr/libexec/idroid-location; then echo native; fi"), True).strip():
            raise RuntimeError("Run tools/desktop/firmware.py before updating a desktop with native services")
    if args.apk:
        subprocess.run([*adb, "install", "-r", "-t", args.apk], check=True)
    apk = next((line[8:] for line in shell(f"pm path {PACKAGE}", True).splitlines()
                if line.startswith("package:/") and line.endswith("/base.apk")), None)
    if not apk:
        raise RuntimeError("Install HakiOS Desktop first or specify --apk")
    if args.reserve_mib:
        check_space(args.image, args.reserve_mib, shell)
    libs = str(Path(apk).parent / "lib/arm64")
    home = shell(private("pwd"), True).strip()
    incoming = "files/.incoming-" + uuid.uuid4().hex
    root = shlex.quote(f"{home}/{incoming}/root")
    empty = 'for f in files/root files/disks files/setup-by-script; do if test -e "$f" || test -L "$f"; then echo "$f already exists" >&2; exit 1; fi; done'
    guard = installed if args.update else empty
    shell(private(f"{guard}; test -x {shlex.quote(libs)}/libhakios16.so; mkdir -p {incoming}/root"))
    try:
        command = [sys.executable, "-B", HERE / "stage.py", args.image, args.registry,
                   "--runtime", args.runtime, "--jobs", args.jobs, "--work", args.work]
        if args.update:
            command.append("--update")
        with subprocess.Popen(command, stdout=subprocess.PIPE) as producer:
            with subprocess.Popen(["gzip", "-1"], stdin=producer.stdout, stdout=subprocess.PIPE) as pack:
                producer.stdout.close()
                extract = private(f"cd {incoming}/root; set -o pipefail; gzip -dc | tar -xf -")
                with subprocess.Popen([*adb, "shell", "-T", extract], stdin=pack.stdout) as receiver:
                    pack.stdout.close()
                    statuses = [receiver.wait(), pack.wait(), producer.wait()]
                    if any(statuses):
                        raise RuntimeError(f"Staging failed (adb, gzip, APFS): {statuses}")
        if args.update:
            shell(f"am force-stop {PACKAGE}")
            shell(private(f'{installed}; target=$(cd files/root && pwd -P); cd {root}; '
                          'for dir in usr/libexec System/Library/LaunchDaemons System/Library/xpc; do '
                          'test "$(cd "$target/$dir" && pwd -P)" = "$target/$dir"; done; '
                          'if test ! -f "$target/usr/libexec/hakios-desktop.dylib"; then '
                          'for cache in "$target"/private/var/mobile/Containers/Data/InternalDaemon/*/Library/Caches/'
                          '*com.apple.LaunchServices-4035-v2.csstore; do '
                          'if test -f "$cache" && test ! -L "$cache"; then '
                          'mv -nT "$cache" "$cache.pre-arm64"; test ! -e "$cache"; fi; done; fi; '
                          'for path in usr/libexec/* '
                          'System/Library/LaunchDaemons/*.plist System/Library/xpc/launchd.plist; do '
                          'test -f "$path"; mv -fT "$path" "$target/$path"; done'))
        else:
            jobs = f"{root}/System/Library/xpc/launchd.plist"
            shell(private(f"test -f {root}/.hakios16; mv {jobs} {incoming}/launchd.plist; "
                          f"{shlex.quote(libs)}/libfwprep.so data -root {root} -ikernel {shlex.quote(libs)}/libhakios16.so; "
                          f"mv {incoming}/launchd.plist {jobs}; test -f {incoming}/disks/disk0s1"))
            shell(private(f"{empty}; mv -nT {incoming}/disks files/disks; test ! -e {incoming}/disks; "
                          f"if ! mv -nT {incoming}/root files/root || test -e {incoming}/root; then "
                          f"mv -T files/disks {incoming}/disks; exit 1; fi; touch files/setup-by-script"))
    finally:
        shell(private(f"rm -rf {incoming}"))
    if args.launch:
        shell(f"am start -W -n {PACKAGE}/.MainActivity")


def main():
    base = REPO / "out/userspace"
    parser = argparse.ArgumentParser()
    parser.add_argument("--serial", required=True)
    parser.add_argument("--apk", type=Path)
    parser.add_argument("--image", type=Path, default=REPO / "userland/system.apfs")
    parser.add_argument("--jobs", type=Path, default=REPO / "userland/root/LaunchDaemons")
    parser.add_argument("--registry", type=Path, default=base / "desktop/registry")
    parser.add_argument("--work", type=Path, default=base / "desktop")
    parser.add_argument("--runtime", type=Path, default=base / "runtime")
    parser.add_argument("--launch", action="store_true")
    parser.add_argument("--update", action="store_true", help="Refresh the 20F66 desktop jobs and helpers in place")
    parser.add_argument("--reserve-mib", type=int, default=0,
                        help="Check expanded APFS files plus this much /data space before the first extraction")
    args = parser.parse_args()
    if args.reserve_mib < 0 or (args.update and args.reserve_mib):
        parser.error("Use a positive reserve only for the first installation")
    install(args)


if __name__ == "__main__":
    main()
