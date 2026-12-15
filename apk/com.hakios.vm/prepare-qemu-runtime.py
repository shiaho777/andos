import argparse
import shutil
import struct
from pathlib import Path


ANDROID_LIBRARIES = {"libandroid.so", "libc.so", "libdl.so", "liblog.so", "libm.so"}
FIRMWARE = ("edk2-aarch64-code.fd", "edk2-arm-vars.fd", "vgabios-ramfb.bin", "edk2-licenses.txt")
PRIVATE_LIBRARIES = {
    "libcrypto.so": "libqcrypt.so",
    "liblz4.so": "libqz4.so",
    "liblzma.so": "libqxz.so",
    "libssl.so": "libqsl.so",
    "libz.so": "libq.so",
    "libzstd.so": "libqzst.so",
}


def dynamic_names(binary):
    if binary[:6] != b"\x7fELF\x02\x01" or struct.unpack_from("<H", binary, 18)[0] != 183:
        raise ValueError("expected a little-endian AArch64 ELF")
    table_offset, = struct.unpack_from("<Q", binary, 32)
    record_size, count = struct.unpack_from("<HH", binary, 54)
    programs = [
        struct.unpack_from("<II6Q", binary, table_offset + index * record_size)
        for index in range(count)
    ]
    segment = next(program for program in programs if program[0] == 2)
    entries = []
    for offset in range(segment[2], segment[2] + segment[5], 16):
        tag, value = struct.unpack_from("<qQ", binary, offset)
        if tag == 0:
            break
        entries.append((tag, value))
    string_address = next(value for tag, value in entries if tag == 5)
    load = next(program for program in programs
                if program[0] == 1 and program[3] <= string_address < program[3] + program[5])
    strings = load[2] + string_address - load[3]
    names = []
    for tag, offset in entries:
        if tag in (1, 14):
            start = strings + offset
            end = binary.index(0, start)
            names.append((tag, start, end, binary[start:end].decode("ascii")))
    return names


def prepare(prefix, output):
    libraries = output / "jniLibs" / "arm64-v8a"
    firmware = output / "assets" / "qemu"
    libraries.mkdir(parents=True, exist_ok=True)
    firmware.mkdir(parents=True, exist_ok=True)
    pending = [(prefix / "bin/qemu-system-aarch64", "libhakios_qemu.so")]
    installed = {}
    while pending:
        source, name = pending.pop()
        source = source.resolve(strict=True)
        previous = installed.get(name)
        if previous == source:
            continue
        if previous is not None or prefix not in source.parents:
            raise ValueError(f"invalid library path for {name}: {source}")
        installed[name] = source
        binary = bytearray(source.read_bytes())
        for tag, start, end, dependency in dynamic_names(binary):
            if dependency in ANDROID_LIBRARIES:
                continue
            if "/" in dependency or not dependency.startswith("lib") or ".so" not in dependency:
                raise ValueError(f"invalid shared library name: {dependency}")
            packaged = dependency.split(".so", 1)[0] + ".so"
            if tag == 1:
                pending.append((prefix / "lib" / dependency, packaged))
            binary[start:end] = packaged.encode("ascii").ljust(end - start, b"\0")
        if name == "libslirp.so":
            resolver = b"/data/data/com.termux/files/usr/etc/resolv.conf\0"
            if binary.count(resolver) != 1:
                raise ValueError("Termux libslirp resolver path not found")
            binary = binary.replace(resolver, b"resolv.conf\0".ljust(len(resolver), b"\0"))
        destination = libraries / name
        destination.write_bytes(binary)
        destination.chmod(0o755)
    for name in FIRMWARE:
        shutil.copyfile(prefix / "share/qemu" / name, firmware / name)
    keymap = firmware / "keymaps/en-us"
    keymap.parent.mkdir(exist_ok=True)
    shutil.copyfile(prefix / "share/qemu/keymaps/en-us", keymap)
    print(f"Prepared {len(installed)} Android native files in {output}")


def stage_libraries(source, output):
    libraries = sorted(source.glob("lib*.so"))
    if not (source / "libhakios_qemu.so").is_file():
        raise ValueError(f"missing QEMU executable in {source}")
    names = {PRIVATE_LIBRARIES.get(path.name, path.name) for path in libraries}
    if len(names) != len(libraries):
        raise ValueError(f"conflicting QEMU library filenames in {source}")

    output.mkdir(parents=True, exist_ok=True)
    for path in libraries:
        binary = bytearray(path.read_bytes())
        for tag, start, end, name in dynamic_names(binary):
            library = PRIVATE_LIBRARIES.get(name, name)
            if tag == 1 and library not in names and library not in ANDROID_LIBRARIES:
                raise ValueError(f"{path.name} needs {library}, which is missing from {source}")
            if name in PRIVATE_LIBRARIES:
                replacement = library.encode("ascii")
                if len(replacement) > end - start:
                    raise ValueError(f"QEMU library name has insufficient space in {path}: {name}")
                binary[start:end] = replacement.ljust(end - start, b"\0")
        destination = output / PRIVATE_LIBRARIES.get(path.name, path.name)
        destination.write_bytes(binary)
        destination.chmod(0o755)
    for old in output.glob("lib*.so"):
        if old.name not in names:
            old.unlink()


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--stage-libraries", action="store_true")
    parser.add_argument("source", type=Path)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    source = args.source.resolve(strict=True)
    if args.stage_libraries:
        stage_libraries(source, args.output)
    else:
        prepare(source, args.output)
