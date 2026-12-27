import argparse
import functools
import hashlib
import io
import json
import os
from pathlib import Path
import plistlib
import posixpath
import subprocess
import sys
import tarfile
import tempfile

REPO = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(REPO / "tools/userspace"))
sys.path.insert(0, str(REPO / "userland"))
import build
import firmware
from desktop_jobs import widget_jobs

JOBS = "System/Library/LaunchDaemons"
REGISTRY = "System/Library/Caches/idroid"
SPRINGBOARD = "System/Library/CoreServices/SpringBoard.app/SpringBoard"
READY = "usr/libexec/hakios-home"
DESKTOP = "usr/libexec/hakios-desktop.dylib"
LAUNCH_CONFIG = "System/Library/xpc/launchd.plist"
DISPLAY_PREFS = "private/var/Managed Preferences/mobile/com.apple.backboardd.plist"
REQUIRED = ("sbin/launchd.ios", SPRINGBOARD, "usr/libexec/backboardd", "usr/libexec/xpcproxy")


def member(path, kind, mode):
    if any(x in ("", ".", "..") for x in path.split("/")) or "\0" in path:
        raise ValueError(f"Invalid archive path: {path!r}")
    entry = tarfile.TarInfo(path)
    entry.type = kind
    entry.mode = mode
    return entry


def link_target(path, target):
    if not target or "\0" in target:
        raise ValueError(f"Empty link: {path}")
    parent = posixpath.dirname(path) or "."
    dest = posixpath.normpath(posixpath.join("/", parent, target)).lstrip("/")
    return posixpath.relpath(dest or ".", parent)


def write_file(archive, name, data, executable=False):
    entry = member(name, tarfile.REGTYPE, 0o755 if executable else 0o644)
    entry.size = len(data)
    archive.addfile(entry, io.BytesIO(data))


def jobs_from(directory, volume):
    jobs = {}
    for path in sorted(directory.glob("com.apple.*.plist")):
        data = path.read_bytes()
        job = plistlib.loads(data)
        if job["Label"] != path.stem:
            raise ValueError(f"Unexpected label: {path.name}")
        if path.stem == "com.apple.backboardd":
            env = job.setdefault("EnvironmentVariables", {})
            env.setdefault("CA_DISABLE_DIRTY_REGIONS", "1")
            data = plistlib.dumps(job, fmt=plistlib.FMT_BINARY)
        jobs[path.name] = data
    for label in ("SpringBoard", "runningboardd", "backboardd", "notifyd", "lsd"):
        if f"com.apple.{label}.plist" not in jobs:
            raise ValueError(f"Missing launch job: {label}")
    jobs["com.hakios.home.plist"] = plistlib.dumps({
        "Label": "com.hakios.home", "ProgramArguments": ["/" + READY],
        "RunAtLoad": True, "UserName": "mobile", "StandardErrorPath": "/dev/console",
    }, fmt=plistlib.FMT_BINARY)
    extras = widget_jobs()
    for label, program, services in (
        ("calaccessd", "/System/Library/PrivateFrameworks/CalendarDaemon.framework/Support/calaccessd",
         ("com.apple.calaccessd", "com.apple.calaccessd.xpc", "com.apple.corespotlight.daemon.calendar",
          "com.apple.usernotifications.delegate.com.apple.mobilecal")),
        ("nsurlsessiond", "/usr/libexec/nsurlsessiond", ("com.apple.nsurlsessiond",)),
        ("remindd", "/usr/libexec/remindd", ("com.apple.remindd",)),
        ("financed", "/System/Library/PrivateFrameworks/FinanceKit.framework/financed",
         ("com.apple.financed.service.coredatastore",)),
        ("TextInput", "/System/Library/TextInput/kbd", ("com.apple.TextInput", "com.apple.TextInput.preferences")),
        ("pasteboard.pasted", "/System/Library/PrivateFrameworks/Pasteboard.framework/Support/pasted",
         ("com.apple.pasteboard.pasted",)),
        ("fontservicesd", "/System/Library/PrivateFrameworks/FontServices.framework/Support/fontservicesd",
         ("com.apple.fontservicesd",)),
        ("nanoregistryd", "/usr/libexec/nanoregistryd", ("com.apple.nanoregistry", "com.apple.nanoregistryd")),
        ("nanoregistrylaunchd", "/usr/libexec/nanoregistrylaunchd", ("com.apple.nanoregistrylaunchd",)),
        ("tccd", "/System/Library/PrivateFrameworks/TCC.framework/Support/tccd", ("com.apple.tccd",)),
    ):
        extras.append({"Label": "com.apple." + label, "ProgramArguments": [program],
                       "UserName": "mobile", "MachServices": dict.fromkeys(services, True),
                       "StandardErrorPath": "/dev/console", "POSIXSpawnType": "Adaptive"})
    extras.append({
        "Label": "com.apple.PosterBoard",
        "ProgramArguments": ["/Applications/PosterBoard.app/PosterBoard"],
        "MachServices": {"com.apple.posterboardservices.services": True},
        "UserName": "mobile", "StandardErrorPath": "/dev/console", "POSIXSpawnType": "Interactive",
    })
    extras.append({
        "Label": "com.apple.donotdisturbd",
        "ProgramArguments": ["/System/Library/PrivateFrameworks/DoNotDisturbServer.framework/Support/donotdisturbd"],
        "MachServices": dict.fromkeys(("com.apple.donotdisturb.service", "com.apple.donotdisturb.service.non-launching",
                                       "com.apple.donotdisturb.availability.service",
                                       "com.apple.donotdisturb.appconfiguration.service"), True),
        "UserName": "mobile", "StandardErrorPath": "/dev/console",
    })
    for label, program, services in (
        ("biometrickitd.pearl", "libexec/biometrickitd", ("pearld", "biometrickitd")),
        ("mobileactivationd", "libexec/mobileactivationd", ("mobileactivationd",)),
        ("securityd", "libexec/securityd", ("securityd",)),
        ("trustd", "libexec/trustd", ("trustd",)),
        ("configd", "libexec/configd", tuple("SystemConfiguration." + service for service in
                                            ("configd", "configd.watchdog", "DNSConfiguration", "IPMonitorControl", "NetworkInformation"))),
        ("profiled", "libexec/profiled", ("managedconfiguration.profiled", "managedconfiguration.profiled.public")),
        ("dasd", "libexec/dasd", ("duetactivityscheduler",)),
        ("mobile.installd", "libexec/installd", ("mobile.installd",)),
    ):
        extras.append({"Label": "com.apple." + label, "ProgramArguments": ["/usr/" + program],
                       "MachServices": {"com.apple." + service: True for service in services},
                       "StandardErrorPath": "/dev/console", "POSIXSpawnType": "Interactive"})
    for job in extras:
        program = job["ProgramArguments"][0].lstrip("/")
        item = volume.lookup(program)
        if not item or item[1] != 8:
            continue
        name = job["Label"] + ".plist"
        if name in jobs:
            if job["Label"] not in ("com.apple.calaccessd", "com.apple.email.maild"):
                continue
            existing = plistlib.loads(jobs[name])
            for service in job["MachServices"]:
                existing.setdefault("MachServices", {}).setdefault(service, True)
            job = existing
        jobs[name] = plistlib.dumps(job, fmt=plistlib.FMT_BINARY)
    springboard = plistlib.loads(jobs["com.apple.SpringBoard.plist"])
    env = springboard.setdefault("EnvironmentVariables", {})
    env.setdefault("MallocSpaceEfficient", "1")
    if not any(name.lower() == "com.apple.commcenter.plist" or
               any(service.lower().startswith("com.apple.commcenter") for service in plistlib.loads(data).get("MachServices", {}))
               for name, data in jobs.items()):
        env.setdefault("HAKIOS_NO_COMMCENTER", "1")
    services = springboard.setdefault("MachServices", {})
    if services.get("com.apple.usernotifications.usernotificationservice"):
        services.setdefault("com.apple.usernotificationsserver.DefaultDataProviderFactory", True)
    jobs["com.apple.SpringBoard.plist"] = plistlib.dumps(springboard, fmt=plistlib.FMT_BINARY)
    for name in ("com.apple.chronod.plist", "com.apple.PosterBoard.plist"):
        if name in jobs:
            job = plistlib.loads(jobs[name])
            job.setdefault("EnvironmentVariables", {})["RB_DISABLE_GPU"] = "1"
            if name == "com.apple.chronod.plist":
                job["RunAtLoad"] = True
            jobs[name] = plistlib.dumps(job, fmt=plistlib.FMT_BINARY)
    return jobs


def guest_binary(source, target, *options):
    sdk = Path(os.environ.get("THEOS", REPO / "xnu-deps/theos-mac")) / "sdks/iPhoneOS16.5.sdk"
    with tempfile.TemporaryDirectory() as folder:
        binary = Path(folder) / Path(target).name
        subprocess.run(["xcrun", "clang", "-target", "arm64-apple-ios16.5", "-isysroot", sdk,
                        "-fblocks", "-Wall", "-Werror", "-Os", *options, "-o", binary, Path(__file__).with_name(source)],
                       check=True, stdout=sys.stderr)
        subprocess.run(["codesign", "--force", "--sign", "-", "--timestamp=none", binary],
                       check=True, stdout=sys.stderr)
        return binary.read_bytes()


def service_cache(volume):
    frameworks = {}
    extensions = {}

    @functools.lru_cache(maxsize=128)
    def entries(path):
        if path:
            parent, _, name = path.rpartition("/")
            node = entries(parent).get(name)
            if not node or node[1] != 4:
                return {}
            oid = node[0]
        else:
            oid = build.apfs.ROOT_DIR_INO_NUM
        return {name: (child, kind) for name, child, kind in volume.dir_entries(oid)}

    def executable(path):
        entry = entries(path).get("Info.plist")
        if not entry or entry[1] != 8:
            return None
        info = plistlib.loads(volume.inode(entry[0]).contents())
        name = info.get("CFBundleExecutable")
        if not name or "/" in name or name in (".", ".."):
            return None
        return {"_infoPlist": info, "_executablePath": f"/{path}/{name}"}

    def children(path, suffix):
        for name, (_, kind) in entries(path).items():
            if kind == 4 and name.endswith(suffix):
                yield path + "/" + name

    def present(item):
        if not item:
            return False
        path, name = posixpath.split(item["_executablePath"][1:])
        entry = entries(path).get(name)
        return entry and entry[1] == 8

    for base in ("System/Library/Frameworks", "System/Library/PrivateFrameworks",
                 "Applications", "System/Library/CoreServices"):
        for package in children(base, (".framework", ".app")):
            for folder in ("PlugIns", "Extensions"):
                for bundle in children(f"{package}/{folder}", ".appex"):
                    extension = executable(bundle)
                    if present(extension):
                        extensions["/" + bundle] = extension
            services = []
            for bundle in children(package + "/XPCServices", ".xpc"):
                service = executable(bundle)
                if present(service):
                    services.append(service)
            if services:
                host = executable(package)
                if host:
                    frameworks[host["_executablePath"]] = {"_serviceBundles": services}
    return {"AppExtensions": extensions, "SystemLibraryTreeState": frameworks}


def native_services(jobs, services, bridges):
    files = {}
    for path in firmware.FILES:
        name = Path(path).name
        data = firmware.verified(path, (services / name).read_bytes())
        if path == firmware.PROGRAM:
            files[path] = data
            continue
        job = plistlib.loads(data)
        if name == "com.apple.locationd.plist":
            for key in ("KeepAlive", "LaunchEvents", "StartInterval"):
                job.pop(key, None)
        jobs[name] = plistlib.dumps(job, fmt=plistlib.FMT_BINARY)
    for label, program, user in (("dev.idroid.location", "idroid-location", "root"),
                                 ("com.hakios.weatherkit", "hakios-weather", "mobile")):
        path = f"usr/libexec/{program}"
        files[path] = (bridges / program).read_bytes()
        job = {"Label": label, "ProgramArguments": ["/" + path], "UserName": user, "RunAtLoad": True,
               "ProcessType": "Background", "StandardErrorPath": "/dev/null"}
        if program == "idroid-location":
            job["KeepAlive"] = {"SuccessfulExit": False}
            job["ThrottleInterval"] = 60
        else:
            job.pop("RunAtLoad")
            job["Sockets"] = {"Forecast": {"SockType": "stream", "SockPathMode": 0o600,
                                           "SockPathName": "/private/var/run/hakios-weather.sock"}}
            job["ThrottleInterval"] = 2
        jobs[label + ".plist"] = plistlib.dumps(job, fmt=plistlib.FMT_BINARY)
    return files


def write_jobs(archive, jobs, cache, services):
    for path, data in services.items():
        write_file(archive, path, data, True)
    write_file(archive, READY, guest_binary("home.c", READY), True)
    library = guest_binary("Desktop.m", DESKTOP, "-fobjc-arc", "-dynamiclib", "-framework", "Foundation",
                           Path(__file__).with_name("Weather.m"), "-framework", "UIKit", "-framework", "QuartzCore",
                           "-framework", "CoreGraphics", "-framework", "CoreFoundation",
                           "-install_name", "/" + DESKTOP)
    write_file(archive, DESKTOP, library, True)
    archive.addfile(member(JOBS, tarfile.DIRTYPE, 0o755))
    for name, data in jobs.items():
        write_file(archive, f"{JOBS}/{name}", data)
    config = {"LaunchDaemons": {f"/{JOBS}/{name}": plistlib.loads(data) for name, data in jobs.items()},
              "LaunchAgents": {}, "LaunchAngels": {}, **cache}
    write_file(archive, LAUNCH_CONFIG, plistlib.dumps(config, fmt=plistlib.FMT_BINARY))


def stage(volume, index, jobs, registry, output, services):
    for name in REQUIRED:
        item = volume.lookup(name)
        if not item or item[1] != 8:
            raise ValueError(f"Missing iOS program: {name}")
    files = {e["name"]: e for e in index["files"]}
    display = {}
    links = {}
    seen = set()
    count = 0

    def walk(archive, oid, prefix):
        nonlocal count
        if oid in seen:
            raise ValueError(f"Duplicate directory: {prefix}")
        seen.add(oid)
        for name, child, kind in volume.dir_entries(oid):
            if "/" in name or name in ("", ".", ".."):
                raise ValueError("Invalid APFS name")
            path = prefix + name
            if path in services or path in ("sbin/launchd", JOBS, LAUNCH_CONFIG, REGISTRY, READY, DESKTOP):
                continue
            if kind == 4:
                archive.addfile(member(path, tarfile.DIRTYPE, 0o755))
                walk(archive, child, path + "/")
            elif kind == 10:
                target = volume.inode(child).contents().decode()
                links[path] = link_target(path, target)
            elif kind == 8:
                node = volume.inode(child)
                data = node.contents()
                if len(data) != node.size:
                    raise ValueError(f"Short file: {path}")
                if path == DISPLAY_PREFS:
                    display.update(plistlib.loads(data))
                    continue
                if path in files:
                    e = files.pop(path)
                    if hashlib.sha256(data).hexdigest() != e["sha256"]:
                        raise ValueError(f"Source mismatch: {path}")
                    data = build.prepare_cache(data, e["reads"], e["slides"])
                    if hashlib.sha256(data).hexdigest() != e["prepared"]:
                        raise ValueError(f"Prepared cache mismatch: {path}")
                dest = "sbin/launchd" if path == "sbin/launchd.ios" else path
                write_file(archive, dest, data, node.mode & 0o111 or path in REQUIRED)
                del data
                count += 1
                if count % 5000 == 0:
                    print(f"{count} files", file=sys.stderr)

    with tarfile.open(fileobj=output, mode="w|", format=tarfile.GNU_FORMAT, bufsize=1 << 20) as archive:
        walk(archive, build.apfs.ROOT_DIR_INO_NUM, "")
        if files:
            raise ValueError(f"Missing system files: {list(files)}")
        for row in (REPO / "sysimage/var.skel").read_text().splitlines():
            parts = row.split("\t")
            name = parts[-1].lstrip("/")
            if not name.startswith("private/var/"):
                raise ValueError(name)
            if parts[0] == "d":
                archive.addfile(member(name, tarfile.DIRTYPE, 0o755))
            elif parts[0] == "l":
                links[name] = link_target(name, parts[1])
        write_jobs(archive, jobs, service_cache(volume), services)
        display["BKHideAppleLogoOnLaunch"] = True
        write_file(archive, DISPLAY_PREFS, plistlib.dumps(display, fmt=plistlib.FMT_BINARY))
        write_file(archive, ".hakios16", b"20F66\n")
        archive.addfile(member(REGISTRY, tarfile.DIRTYPE, 0o755))
        for name in ("registry.bin", "registry.version", "DeviceTree"):
            write_file(archive, f"{REGISTRY}/{name}", (registry / name).read_bytes())
        identity = ("machine=iPhone10,3\nboard=D22AP\ntarget_type=D22\nos_version=16.5\nos_build=20F66\n"
                    "kern_version=Darwin Kernel Version 22.5.0: HakiOS xnu-8796.121.2/RELEASE_ARM64_T8015\n"
                    "panel_width=1125\npanel_height=2436\npanel_ppi=458\n")
        write_file(archive, f"{REGISTRY}/identity", identity.encode())
        for path, target in links.items():
            entry = member(path, tarfile.SYMTYPE, 0o777)
            entry.linkname = target
            archive.addfile(entry)
    print(f"{count} regular files, {len(links)} links, {len(jobs)} launch jobs", file=sys.stderr)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("image", type=Path)
    parser.add_argument("registry", type=Path)
    parser.add_argument("--runtime", type=Path, default=REPO / "out/userspace/runtime")
    parser.add_argument("--jobs", type=Path, default=REPO / "userland/root/LaunchDaemons")
    parser.add_argument("--update", action="store_true")
    parser.add_argument("--work", type=Path, default=firmware.OUTPUT.parent)
    args = parser.parse_args()
    if sys.stdout.isatty():
        parser.error("Redirect stdout to a tar archive or an installer")
    index = json.loads((args.runtime / "assets/userspace/index.json").read_text())
    if (index.get("systemVersion"), index.get("systemBuild"), index["revision"]) != ("16.5", "20F66", build.REV):
        parser.error("Expected the matching iOS 16.5 runtime")
    if build.digest(args.image) != index["image"]:
        parser.error("System image does not match the runtime")
    registry = args.registry / REGISTRY
    if not args.update and "machine=iPhone10,3" not in (registry / "identity").read_text().splitlines():
        parser.error("Expected a D22AP registry")
    disk = build.apfs.Container(args.image)
    try:
        volume = disk.volumes()[0]
        jobs = jobs_from(args.jobs, volume)
        services = {}
        if (args.work / "services").is_dir():
            services = native_services(jobs, args.work / "services", args.work / "bridges")
        if args.update:
            with tarfile.open(fileobj=sys.stdout.buffer, mode="w|", format=tarfile.GNU_FORMAT) as archive:
                write_jobs(archive, jobs, service_cache(volume), services)
        else:
            stage(volume, index, jobs, registry, sys.stdout.buffer, services)
    finally:
        disk.close()


if __name__ == "__main__":
    main()
