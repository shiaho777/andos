import re
import struct
import sys
from pathlib import Path


CACHE_MAGIC = b"dyld_v1   arm64\0"
SIGNATURE_RANGE_OFFSET = 0x28
UUID_OFFSET = 0x58
SUBCACHE_TABLE_OFFSET = 0x188
CACHE_HEADER_SIZE = 0x190
SUBCACHE_ENTRY_SIZE = 56
MAX_SUBCACHES = 64


def validate_cache(path, header, expected_uuid=None):
    if len(header) < UUID_OFFSET + 16 or not header.startswith(CACHE_MAGIC):
        raise ValueError(f"{path.name}: invalid cache header")
    signature_offset, signature_size = struct.unpack_from("<QQ", header, SIGNATURE_RANGE_OFFSET)
    if not signature_size or signature_offset + signature_size != path.stat().st_size:
        raise ValueError(f"{path.name}: incomplete cache file")
    if expected_uuid is not None and header[UUID_OFFSET:UUID_OFFSET + 16] != expected_uuid:
        raise ValueError(f"{path.name}: UUID does not match the main cache")
    return signature_offset


def verify(main_cache):
    with main_cache.open("rb") as stream:
        header = stream.read(CACHE_HEADER_SIZE)
        signature_offset = validate_cache(main_cache, header)
        if len(header) < CACHE_HEADER_SIZE:
            raise ValueError(f"{main_cache.name}: incomplete subcache header")
        offset, count = struct.unpack_from("<II", header, SUBCACHE_TABLE_OFFSET)
        if (not 0 < count <= MAX_SUBCACHES or offset < CACHE_HEADER_SIZE or
                offset + count * SUBCACHE_ENTRY_SIZE > signature_offset):
            raise ValueError(f"{main_cache.name}: invalid subcache table")
        stream.seek(offset)
        table = stream.read(count * SUBCACHE_ENTRY_SIZE)
        if len(table) != count * SUBCACHE_ENTRY_SIZE:
            raise ValueError(f"{main_cache.name}: incomplete subcache table")

    errors = []
    names = set()
    for index in range(count):
        entry_offset = index * SUBCACHE_ENTRY_SIZE
        entry = table[entry_offset:entry_offset + SUBCACHE_ENTRY_SIZE]
        suffix = entry[24:].split(b"\0", 1)[0]
        if not re.fullmatch(rb"\.[0-9A-Za-z]+(?:\.[0-9A-Za-z]+)*", suffix) or suffix in names:
            raise ValueError(f"{main_cache.name}: invalid subcache suffix for entry {index + 1}")
        names.add(suffix)
        path = main_cache.with_name(main_cache.name + suffix.decode("ascii"))
        try:
            with path.open("rb") as stream:
                validate_cache(path, stream.read(UUID_OFFSET + 16), entry[:16])
        except (OSError, ValueError) as error:
            errors.append(str(error))
    if errors:
        raise ValueError("\n".join(errors))


if __name__ == "__main__":
    if len(sys.argv) != 2:
        sys.exit("usage: check-dyld-cache.py MAIN-CACHE")
    try:
        verify(Path(sys.argv[1]))
    except (OSError, ValueError) as error:
        sys.exit(f"dyld cache validation failed:\n{error}")
