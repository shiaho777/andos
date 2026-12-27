import argparse
import functools
import hashlib
import http.client
from pathlib import Path
import runpy
import struct
import sys
import time

REPO = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(REPO / "tools/apfs"))
import apfs

OUTPUT = REPO / "out/userspace/desktop/services"
PROGRAM = "usr/libexec/locationd"
JOBS = "System/Library/LaunchDaemons/"
FILES = {
    JOBS + "com.apple.locationd.plist": "4ce8e8daf9bca20305c5e0c9ba891bfcae39a8c36600c22565bbbb3e61152e50",
    JOBS + "com.apple.weatherd.plist": "bd7017824e7047a2cc543462fd4fe11861bd0e1058cfa0697afcc77c51075200",
    JOBS + "com.apple.nsurlsessiond.plist": "b4067873d50d10c91233a3ab6674b4ab8e626f7fb58a52319129f7e197ac8660",
    PROGRAM: "3348ec8edc8e73d183ef19b33a1fd9b1338a988af2f45b9fa189ccca3f9016c6",
}


def verified(path, data):
    if hashlib.sha256(data).hexdigest() != FILES[path]:
        raise ValueError(f"Expected the original iPhone X 20F66 file: {path}")
    return data


class RootImage:
    def __init__(self):
        fw = runpy.run_path(str(REPO / "sysimage/fetch-from-ipsw.py"))
        self.fetch = fw["fetch"]
        _, method, size, self.size, offset = next(e for e in fw["directory"]() if e[0] == "096-04088-077.dmg")
        if method != 0 or size != self.size:
            raise ValueError("Expected a stored 20F66 system image")
        with self.fetch(offset, offset + 29) as stream:
            header = stream.read(30)
        self.base = offset + 30 + sum(struct.unpack_from("<HH", header, 26))
        self.offset = 0

    def seek(self, pos, origin=0):
        self.offset = (0, self.offset, self.size)[origin] + pos

    def tell(self):
        return self.offset

    @functools.lru_cache(maxsize=64)
    def block(self, start, length):
        end = start + length - 1
        for attempt in range(3):
            try:
                with self.fetch(start, end) as response:
                    if not response.headers.get("Content-Range", "").startswith(f"bytes {start}-{end}/"):
                        raise OSError("Unexpected IPSW range")
                    data = response.read(length)
                if len(data) != length:
                    raise OSError("Short IPSW range")
                return data
            except (OSError, http.client.HTTPException):
                if attempt == 2:
                    raise
                time.sleep(1 + attempt)

    def read(self, length):
        if self.offset < 0 or not 0 < length <= 16 << 20 or self.offset + length > self.size:
            raise ValueError("Invalid DMG read")
        data = self.block(self.base + self.offset, length)
        self.offset += length
        return data


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--dmg", type=Path)
    parser.add_argument("--output", type=Path, default=OUTPUT)
    args = parser.parse_args()
    if all((args.output / Path(path).name).is_file() and
           hashlib.sha256((args.output / Path(path).name).read_bytes()).hexdigest() == expected
           for path, expected in FILES.items()):
        print(f"Verified 20F66 services in {args.output}")
        return
    args.output.mkdir(exist_ok=True, parents=True)
    disk = apfs.Container(args.dmg or RootImage())
    try:
        v = disk.volumes()[0]
        for path in FILES:
            print(path, flush=True)
            lookup = v.lookup(path)
            if not lookup or lookup[1] != 8:
                raise FileNotFoundError(path)
            data = verified(path, v.inode(lookup[0]).contents())
            dest = args.output / Path(path).name
            tmp = dest.with_suffix(".part")
            tmp.write_bytes(data)
            tmp.replace(dest)
    finally:
        disk.close()


if __name__ == "__main__":
    main()
