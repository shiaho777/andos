import argparse
import mmap
import platform
import re
import shutil
import socket
import struct
import subprocess
import sys
import tempfile
import time
from contextlib import nullcontext
from pathlib import Path
from zipfile import ZipFile


ROOT = Path(__file__).resolve().parents[2]
DEFAULT_APK = ROOT / "apk/com.hakios.vm/app/build/outputs/apk/debug/app-debug.apk"


def check_switches(path, ring_address, initial_hz, rates, vm, channel=None):
    offset = ring_address - 0x40000000
    with path.open("r+b") as backing, mmap.mmap(backing.fileno(), 0) as ram:
        if offset < 0 or offset % 16384 or offset + 0x418 > len(ram):
            raise RuntimeError(f"Invalid scanout control address {ring_address:#x}")

        def wait_applied(expected):
            deadline = time.monotonic() + 5
            while True:
                applied, = struct.unpack_from("<I", ram, offset + 0x414)
                if applied == expected:
                    return
                if vm.poll() is not None or time.monotonic() >= deadline:
                    raise RuntimeError(f"Expected guest acknowledgement {expected} Hz, read {applied} Hz")
                time.sleep(.005)

        wait_applied(initial_hz)
        if channel is not None:
            touch_queue = offset + 0x1000
            notify_ready = touch_queue + 16 + 64 * 52 + 16
            if notify_ready + 4 > len(ram) or struct.unpack_from("<I", ram, touch_queue)[0] != 0x484b5432:
                raise RuntimeError("Guest notification queue is unavailable")
            if not (struct.unpack_from("<I", ram, notify_ready)[0] & 2):
                raise RuntimeError("Guest did not advertise refresh notifications")
        for hz in rates:
            ram[offset + 0x410:offset + 0x414] = struct.pack("<I", hz)
            if channel is not None:
                channel.sendall(b"\x1c")
            wait_applied(hz)
            print(f"XNU applied {hz} Hz to the running framebuffer.")


def check_panel_tail(path, descriptor, vm):
    address = int(descriptor[1], 16)
    width, height, stride = (int(value) for value in descriptor.group(2, 3, 4))
    start = address - 0x40000000
    end = start + (height - 1) * stride + (width - 1) * 4
    marker = b"\xa6\x8b\x7c\x19"
    with path.open("r+b") as backing, mmap.mmap(backing.fileno(), 0) as ram:
        if width < 1 or height < 1 or stride < width * 4 + 8 or start < 0 or start + height * stride > len(ram):
            raise RuntimeError("Invalid guest framebuffer extent")
        ram[end:end + 4] = marker
        deadline = time.monotonic() + 45
        while vm.poll() is None and time.monotonic() < deadline:
            magic, sequence = struct.unpack_from("<II", ram, start + width * 4)
            if magic == 0x484b5343 and sequence and ram[end:end + 4] != marker:
                print(f"Guest frame {sequence} reached the last visible pixel at {0x40000000 + end:#x}.")
                return
            time.sleep(.02)
        sequence, = struct.unpack_from("<I", ram, start + width * 4 + 4)
        raise RuntimeError(f"Last visible pixel at {0x40000000 + end:#x} was not redrawn in a published frame "
                           f"(sequence {sequence}, bytes {ram[end:end + 4].hex()})")


def check_display(apk_path, qemu, accel, hz, work, system_disk, switches=(), notify_switches=False, timing=None,
                  panel_tail=False):
    esp = work / "esp/EFI/BOOT"
    esp.mkdir(parents=True)
    with ZipFile(apk_path) as apk:
        for name in ("edk2-aarch64-code.fd", "edk2-arm-vars.fd", "vgabios-ramfb.bin", "ios.bin", "loader.efi"):
            dest = esp / "BOOTAA64.EFI" if name == "loader.efi" else work / name
            with apk.open("assets/qemu/" + name) as source, dest.open("wb") as output:
                shutil.copyfileobj(source, output)
    if timing:
        from vsync_timing import measure, prepare_probe
        metadata = prepare_probe(work.resolve(), hz, switches)
        metadata["accelerator"] = accel
    args = [qemu, "-L", ".", "-M", "virt,gic-version=3", "-cpu", "host", "-accel", accel,
            "-m", "2304", "-smp", "4", "-nodefaults", "-no-reboot", "-display", "none", "-monitor", "none",
            "-drive", "if=pflash,format=raw,readonly=on,file=edk2-aarch64-code.fd",
            "-drive", "if=pflash,format=raw,file=edk2-arm-vars.fd",
            "-drive", "if=virtio,format=raw,file=fat:rw:esp",
            "-device", "loader,file=ios.bin,addr=0xc8000000,force-raw=on", "-device", "ramfb",
            "-serial", "file:guest.log", "-fw_cfg", f"name=opt/hakios/display-hz,string={hz}"]
    if notify_switches:
        args.extend(["-chardev", "socket,id=gpuevent,path=gpuevent.sock,server=on,wait=off", "-serial", "chardev:gpuevent"])
    else:
        args.extend(["-serial", "null"])
    if system_disk:
        (work / "system.apfs").symlink_to(system_disk.resolve())
        args.extend(["-global", "virtio-mmio.force-legacy=false",
                     "-drive", "if=none,id=ios,format=raw,readonly=on,file=system.apfs",
                     "-device", "virtio-blk-device,drive=ios"])
    if panel_tail:
        with (work / "scanout.ram").open("wb") as backing:
            backing.truncate(2304 << 20)
        args.extend(["-object", "memory-backend-file,id=guest-ram,size=2304M,mem-path=scanout.ram,share=on",
                     "-machine", "memory-backend=guest-ram",
                     "-netdev", "hubport,id=panel-peer,hubid=0", "-device", "virtio-net-device,netdev=panel-peer"])
    elif switches:
        with (work / "scanout.ram").open("wb") as backing:
            backing.truncate(128 << 20)
        args.extend(["-object", "memory-backend-file,id=scanout-ram,size=128M,mem-path=scanout.ram,share=on",
                     "-object", "memory-backend-ram,id=guest-ram,size=2176M",
                     "-numa", "node,nodeid=0,memdev=scanout-ram",
                     "-numa", "node,nodeid=1,memdev=guest-ram,cpus=0-3"])
    milestone = b"MiniIOSurface: SpringBoard[" if system_disk else b"MiniIOMobileFramebuffer: display "
    serial = work / "guest.log"
    serial.touch()
    with serial.open("rb") as guest:
        vm = subprocess.Popen(args, cwd=work)
        tail = b""
        refresh_args = []
        kernel_started = False
        ring_address = None
        try:
            deadline = time.monotonic() + (180 if system_disk else 90)
            while time.monotonic() < deadline:
                chunk = guest.read(65536)
                if chunk:
                    text = tail + chunk
                    tail = text[-8192:]
                    if b"UEFI EXCEPTION" in text or b"Debugger message: panic" in text:
                        break
                    cmd = re.search(rb"(?m)^cmdline: ([^\r\n]+)[\r\n]", text)
                    if cmd:
                        refresh_args = [arg for arg in cmd[1].split() if arg.startswith(b"fb_hz=")]
                    descriptor = re.search(rb"HakiOS scanout: ([0-9a-fA-F]+) (\d+) (\d+) (\d+) ([0-9a-fA-F]+)[\r\n]", text)
                    if descriptor:
                        if panel_tail and ring_address is None:
                            check_panel_tail(work / "scanout.ram", descriptor, vm)
                        ring_address = int(descriptor[5], 16)
                    kernel_started |= b"Darwin Kernel Version" in text
                    if kernel_started and milestone in text:
                        if panel_tail and ring_address is None:
                            raise RuntimeError("Missing guest framebuffer geometry")
                        if refresh_args != [f"fb_hz={hz}".encode()]:
                            raise RuntimeError(f"Unexpected XNU refresh arguments: {refresh_args!r}")
                        stage = "SpringBoard allocated a surface" if system_disk else "the framebuffer started"
                        print(f"Packaged EFI passed fb_hz={hz} to XNU and {stage} under {accel}.")
                        if switches:
                            if ring_address is None:
                                raise RuntimeError("Missing shared draw ring address")
                            with (socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) if notify_switches else nullcontext()) as channel:
                                if channel is not None:
                                    channel.connect(str(work / "gpuevent.sock"))
                                if timing:
                                    measure(work, ring_address, hz, switches, vm, channel, timing, metadata)
                                else:
                                    check_switches(work / "scanout.ram", ring_address, hz, switches, vm, channel)
                        return
                    continue
                if vm.poll() is not None:
                    break
                time.sleep(0.1)
            sys.stderr.buffer.write(tail)
            raise RuntimeError(f"Boot did not reach {milestone.decode()!r} with fb_hz={hz}")
        finally:
            if vm.poll() is None:
                vm.terminate()
                try:
                    vm.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    vm.kill()
                    vm.wait()


def main():
    parser = argparse.ArgumentParser(description="Boot the APK's EFI and XNU through framebuffer startup.")
    parser.add_argument("--apk", type=Path)
    parser.add_argument("--qemu", default="qemu-system-aarch64")
    parser.add_argument("--refresh-hz", type=int, default=90)
    parser.add_argument("--switch-hz", type=int, action="append", default=[],
                        help="change the running framebuffer to this rate, repeat for a sequence")
    parser.add_argument("--notify-switches", action="store_true",
                        help="require guest support and send a UART wakeup after each shared-memory refresh request")
    parser.add_argument("--check-panel-tail", action="store_true",
                        help="verify that a guest frame reaches the last visible pixel in physical framebuffer memory")
    parser.add_argument("--vsync-timing", type=Path, metavar="REPORT.json",
                        help="measure two IOKit clients across live rate changes using the latency APK and a temporary probe")
    parser.add_argument("--system-disk", type=Path, help="read-only iOS APFS image to continue through SpringBoard surface allocation")
    args = parser.parse_args()
    if args.vsync_timing:
        if not args.switch_hz:
            pair = [60, 120] if args.refresh_hz != 60 else [120, 60]
            args.switch_hz = pair * 15
        if any(a == b for a, b in zip([args.refresh_hz, *args.switch_hz], args.switch_hz)):
            parser.error("timing each switch requires different consecutive rates")
        if not args.vsync_timing.parent.is_dir():
            parser.error(f"report directory not found: {args.vsync_timing.parent}")
        args.notify_switches = True
        args.apk = args.apk or DEFAULT_APK.parents[1] / "latency/hakios-latency-debug.apk"
    args.apk = args.apk or DEFAULT_APK
    if args.notify_switches and not args.switch_hz:
        parser.error("--notify-switches requires --switch-hz")
    accel = {"Linux": "kvm", "Darwin": "hvf"}.get(platform.system())
    if not accel or platform.machine().lower() not in ("aarch64", "arm64"):
        parser.error("an ARM64 Linux or Apple Silicon host is required")
    if not all(1 <= hz <= 240 for hz in [args.refresh_hz, *args.switch_hz]):
        parser.error("refresh rates must be in 1..240")
    if (args.switch_hz or args.check_panel_tail) and not args.system_disk:
        args.system_disk = ROOT / "userland/system.apfs"
    if args.system_disk and not args.system_disk.is_file():
        parser.error(f"system disk not found: {args.system_disk}")
    qemu = shutil.which(args.qemu)
    if not qemu:
        parser.error(f"QEMU executable not found: {args.qemu}")
    with tempfile.TemporaryDirectory(prefix="hakios-display-boot-") as work:
        check_display(args.apk, str(Path(qemu).resolve()), accel, args.refresh_hz, Path(work), args.system_disk,
                      args.switch_hz, args.notify_switches, args.vsync_timing, args.check_panel_tail)


if __name__ == "__main__":
    main()
