import argparse
from collections import Counter
from contextlib import closing
import hashlib
import io
import json
import math
import re
import shlex
import sqlite3
import subprocess
import tarfile
import tempfile
from pathlib import Path

import firmware
from presentation import GLASS, copy_receipts, surface_releases, surface_totals
from assemble import HERE, REPO, build, run

WORK = REPO / "out/userspace/desktop"
SRC = WORK / "idroid"
OUT = WORK / "metal16"
SDK = REPO / "xnu-deps/theos-mac/sdks/iPhoneOS16.5.sdk"
PACKAGE = "com.hakios.desktop"


LIBRARIES = json.loads((HERE.parent / "reims/board-shaders.json").read_text())


def install_libraries(adb, image):
    disk = firmware.apfs.Container(image)
    try:
        volume = disk.volumes()[0]
        with tempfile.TemporaryFile() as stream:
            with tarfile.open(fileobj=stream, mode="w", format=tarfile.GNU_FORMAT) as archive:
                for path, digest in LIBRARIES.items():
                    entry = volume.lookup(path)
                    if not entry or entry[1] != 8:
                        raise ValueError(f"{image} is missing {path}")
                    data = volume.inode(entry[0]).contents()
                    if hashlib.sha256(data).hexdigest() != digest:
                        raise ValueError(f"Expected the 20F66 library for {path}")
                    info = tarfile.TarInfo(path)
                    info.size = len(data)
                    archive.addfile(info, io.BytesIO(data))
            stream.seek(0)
            checks = " ".join(LIBRARIES)
            command = f"""
cd files
test ! -L root
test "$(cat root/.hakios16)" = 20F66
root=$PWD/root
mkdir -p metal16
cd metal16
mkdir incoming
trap 'rm -rf incoming' EXIT
tar -xf - -C incoming
for file in {checks}; do
    dest="$root/$file"
    test "$(cd "${{dest%/*}}" && pwd -P)" = "${{dest%/*}}"
    test ! -L "$dest"
    if test -e "$dest"; then cmp "incoming/$file" "$dest"; fi
done
for file in {checks}; do mv -nT "incoming/$file" "$root/$file"; done
"""
            subprocess.run([*adb, private(command)], stdin=stream, check=True)
    finally:
        disk.close()


def build_probe():
    OUT.mkdir(parents=True, exist_ok=True)
    run(OUT, "xcrun", "clang", "-target", "arm64-apple-ios16.5", "-isysroot", SDK, "-fobjc-arc",
        "-Os", "-Wall", "-Werror", HERE / "MetalProbe.m", "-framework", "Foundation", "-framework", "Metal",
        "-framework", "CoreFoundation", "-framework", "IOKit", "-framework", "IOSurface", "-o", "hakios-metal")
    run(OUT, "codesign", "--force", "--sign", "-", "hakios-metal")
    run(OUT, "xcrun", "-sdk", "iphoneos", "metal", "-mios-version-min=16.5", "-c",
        HERE.parent / "reims/check.metal", "-o", "check.air")
    run(OUT, "xcrun", "-sdk", "iphoneos", "metallib", "check.air", "-o", "hakios-check.metallib")


def build_shadow():
    run(OUT, "xcrun", "clang", "-target", "arm64-apple-ios16.5", "-isysroot", SDK, "-fobjc-arc",
        "-Os", "-Wall", "-Werror", HERE / "DesktopMetal.m", HERE / "IconShadow.m", HERE / "Forecast.m",
        HERE / "Calendar.m", HERE / "Markers.m", HERE / "Fitness.m", HERE / "Switcher.m", HERE / "Stopwatch.m",
        "-dynamiclib", "-framework", "Foundation",
        "-framework", "Metal", "-framework", "UIKit", "-framework", "CoreGraphics", "-framework", "CoreFoundation",
        "-framework", "QuartzCore", "-framework", "UserNotifications", "-framework", "IOSurface", "-install_name", "/usr/libexec/hakios-shadow.dylib", "-o", "hakios-shadow.dylib")
    run(OUT, "codesign", "--force", "--sign", "-", "hakios-shadow.dylib")
    run(OUT, "xcrun", "-sdk", "iphoneos", "metal", "-mios-version-min=16.5", "-c",
        HERE / "IconShadow.metal", "-o", "shadow.air")
    run(OUT, "xcrun", "-sdk", "iphoneos", "metal", "-mios-version-min=16.5", "-c",
        HERE / "Forecast.metal", "-o", "forecast.air")
    run(OUT, "xcrun", "-sdk", "iphoneos", "metallib", "check.air", "shadow.air", "forecast.air",
        "-o", "hakios-shadow.metallib")


def install_shadow(adb, interactive=False):
    build_shadow()
    files = ["hakios-shadow.metallib", "hakios-shadow.dylib"]
    if interactive:
        run(OUT, "xcrun", "clang", "-target", "arm64-apple-ios16.5", "-isysroot", SDK, "-fobjc-arc",
            "-Os", "-Wall", "-Werror", HERE / "StreetTiles.m", "-dynamiclib", "-framework", "Foundation",
            "-framework", "MapKit", "-framework", "UIKit", "-framework", "CoreLocation",
            "-framework", "CoreGraphics", "-framework", "ImageIO", "-lsqlite3",
            "-install_name", "/usr/libexec/hakios-tiles.dylib", "-o", "hakios-tiles.dylib")
        run(OUT, "codesign", "--force", "--sign", "-", "hakios-tiles.dylib")
        files.append("hakios-tiles.dylib")
    command = """
cd files/root/usr/libexec
tmp=$(mktemp -d .shadow.XXXXXX)
trap 'rm -rf "$tmp"' EXIT
tar -xf - -C "$tmp"
for file in FILES; do
    mv -fT "$tmp/$file" "$file"
done
"""
    with tempfile.TemporaryFile() as stream:
        with tarfile.open(fileobj=stream, mode="w", format=tarfile.GNU_FORMAT) as archive:
            for path in files:
                archive.add(OUT / path, arcname=path)
        stream.seek(0)
        subprocess.run([*adb, private(command.replace("FILES", " ".join(files)))], stdin=stream, check=True)


def check_tiles(path):
    with closing(sqlite3.connect(path.resolve().as_uri() + "?mode=ro&immutable=1", uri=True)) as db:
        db.execute("PRAGMA trusted_schema=OFF")
        values = dict(db.execute("SELECT name,value FROM metadata LIMIT 128"))
        if values.get("format") not in ("png", "jpg", "jpeg") or values.get("scheme", "tms") != "tms":
            raise ValueError("Expected raster PNG or JPEG MBTiles with TMS rows")
        lon, lat, zoom = values.get("center", "").split(",")
        lon, lat, zoom = float(lon), float(lat), int(zoom)
        if not (-180 <= lon < 180 and abs(lat) <= 85.051128 and
                0 <= int(values.get("minzoom", 0)) <= zoom <= int(values.get("maxzoom", 22)) <= 22):
            raise ValueError("Invalid MBTiles center or zoom range")
        if not (values.get("attribution") or values.get("name")):
            raise ValueError("Missing tile attribution or dataset name")
        n = 1 << zoom
        x = math.floor(n * (lon + 180) / 360)
        y = math.floor(n * (1 - math.asinh(math.tan(math.radians(lat))) / math.pi) / 2)
        row = db.execute("SELECT substr(tile_data,1,8),length(tile_data) FROM tiles "
                         "WHERE zoom_level=? AND tile_column=? AND tile_row=?", (zoom, x, n - 1 - y)).fetchone()
        signature = b"\x89PNG\r\n\x1a\n" if values["format"] == "png" else b"\xff\xd8\xff"
        if not row or not isinstance(row[0], bytes) or not 8 < row[1] <= 4194304 or not row[0].startswith(signature):
            raise ValueError("Missing or unsupported MBTiles center tile")


def install_tiles(adb, path):
    command = """
cd files/root/private/var/idroid
tmp=$(mktemp .tiles.XXXXXX)
trap 'rm -f "$tmp"' EXIT
cat > "$tmp"
test "$(sha256sum "$tmp" | cut -d' ' -f1)" = DIGEST
mv -fT "$tmp" streets.mbtiles
"""
    with path.open("rb") as stream:
        subprocess.run([*adb, private(command.replace("DIGEST", build.digest(path)))], stdin=stream, check=True)


def private(command):
    return shlex.join(["run-as", PACKAGE, "sh", "-ec", command])


NATIVE_APPS = {"Maps", "Fitness", "MobileTimer", "MobileCal", "Calculator", "Preferences"}
WIDGETS = {"CalendarWidgetExtension", "WeatherWidget", "FitnessWidget"}
COPY_OR_CLEAR = {"?", "Clear::clear_fragment", "ImageCopy::imageCopy_fragment", "attachment_clear_frag_lph",
                 "inplace_copy_lph"}


def verify_springboard(adb, live=True, weather=False, interactive=False, verify_native=False,
                       verify_fitness=False, verify_summary=False):
    interactive |= verify_native or verify_fitness or verify_summary
    command = """
cd files
test "$(cat metal16/level)" = MODE
test "$(cat root/private/var/idroid/home-ready)" = 1
cd root/private/var/idroid
cat icon-shadow.log
if test -f legibility.log; then cat legibility.log; fi
for name in calendar streets pages fitness switcher stopwatch; do if test "$name.log" -nt icon-shadow.log; then cat "$name.log"; fi; done
if test -f SpringBoard-forecast.log; then cat SpringBoard-forecast.log; fi
if test Weather-forecast.log -nt icon-shadow.log; then cat Weather-forecast.log; fi
cd ../../../..
grep -E 'IOSurface ([0-9]+ (deferred|reclaimed)|totals )' ikernel.log || :
grep -E '^gpu-host: (cb [0-9]+ |frame: op=present |present writers: |copy stall: |copy wait: |swap queue: |on glass: |(late|retired|refused) copy: )|a draw with no pipeline state set|was not carried out: NoFunction' gpu-host.log
""".replace("MODE", "interactive" if interactive else "weather" if weather else "springboard")
    result = subprocess.run([*adb, private(command)], stdout=subprocess.PIPE, text=True, errors="replace")
    if result.returncode:
        raise SystemExit("Run the requested mode with --trace-draws and --trace-frames and unlock Home first")
    check_trace(result.stdout, weather, adb if live else None, interactive, verify_native, verify_fitness, verify_summary)


def check_trace(trace, weather, adb=None, interactive=False, verify_native=False, verify_fitness=False,
                verify_summary=False):
    verify_fitness |= verify_summary
    interactive |= verify_native or verify_fitness
    lines = trace.splitlines()
    if not lines:
        raise SystemExit("Missing SpringBoard trace")
    match = re.fullmatch(r"SpringBoard pid=\d+ hakios_icon_shadow (\d+)x(\d+) matched=(\d+)", lines[0])
    if not match or int(match[1]) * int(match[2]) != int(match[3]) or not int(match[3]):
        raise SystemExit("No matching SpringBoard mask: " + lines[0])
    draws = frames = shown = waiting = legibility = 0
    published = {}
    validated_label = None
    forecast_draws = Counter()
    sync = Counter()
    pending = set()
    confirmed = set()
    swap_ids = {}
    unmatched = set()
    late = set()
    retired = set()
    refused = set()
    native = Counter()
    shaders = {}
    composed = set()
    displayed = set()
    features = Counter()
    composed_features = set()
    visible_features = set()
    calendar_size = tile_report = page_size = fitness_window = None
    app_composed = app_shown = False
    delayed = set()
    recovered = set()
    pending_swaps = {}
    blocked = Counter()
    resubmitted = set()
    stalls = resets = 0
    fitness_history = False
    fitness_summary = None
    copy_waits = {}
    merged = {}
    glass = set()
    summary_presented = False
    hand_size = card_outline = None
    owners = {}
    for line in lines[1:]:
        if (verify_native or verify_fitness) and "was not carried out: NoFunction" in line:
            raise SystemExit("Missing Metal pipeline function")
        if (verify_native or verify_fitness) and "a draw with no pipeline state set" in line:
            raise SystemExit("Metal draw without a bound pipeline")
        if re.fullmatch(r"SpringBoard hakios_page_indicator [1-9]\d*x[1-9]\d*", line):
            page_size = line.split()[-1]
            continue
        if re.fullmatch(r"MobileTimer hakios_stopwatch [1-9]\d*x[1-9]\d*", line):
            hand_size = line.split()[-1]
            continue
        if re.fullmatch(r"SpringBoard switcher shadowPath [1-9]\d*x[1-9]\d* radius=\d+[.]\d+", line):
            card_outline = line
            continue
        if re.fullmatch(r"Fitness pid=\d+ summary=FitnessApp[.]ActivityTileViewController sections=[1-9]\d* "
                        r"visible=[1-9]\d* rings=ARUIRingsView", line):
            fitness_summary = line
            continue
        if re.fullmatch(r"Fitness pid=\d+ history=MonthViewController rings=ARUIRingsView", line):
            fitness_history = True
            continue
        if re.fullmatch(r"Fitness pid=\d+ (?:welcome )?root=\w+", line):
            fitness_window = line
            continue
        if re.fullmatch(r"MobileCal hakios_calendar [1-9]\d*x[1-9]\d*", line):
            calendar_size = line.split()[-1]
            continue
        if re.fullmatch(r"Maps MKTileOverlay loaded=[1-9]\d* z=\d+(?: hits=\d+ parents=\d+ missing=\d+)?", line):
            tile_report = line
            continue
        label = re.fullmatch(r"SpringBoard hakios_legibility (\d+)x(\d+) opacity=(\d+) matched=(\d+)", line)
        if label:
            if not (0 < int(label[3]) <= 255 and 0 < int(label[4]) == int(label[1]) * int(label[2])):
                raise SystemExit("Invalid legibility calibration")
            validated_label = line
            continue
        publication = re.fullmatch(r"(SpringBoard|Weather) hakios_forecast (\d+x\d+) surface=([1-9]\d*)", line)
        if publication:
            published[publication[1]] = publication[2]
            continue
        fence = GLASS.fullmatch(line)
        if fence:
            glass.add(int(fence[1]))
            if "fitness_summary" in visible_features:
                summary_presented = True
            continue
        merge = re.fullmatch(r"gpu-host: swap queue: swap_ns=(\d+) merged=(\d+)", line)
        if merge:
            merged[merge[1]] = int(merge[2])
            continue
        extended = re.fullmatch(r"gpu-host: copy wait: seq=(\d+) swap=\d+ us=(\d+)", line)
        if extended:
            copy_waits[extended[1]] = int(extended[2])
            continue
        if line.startswith("gpu-host: copy stall:"):
            stalls += 1
            continue
        if line.startswith("gpu-host: present writers:"):
            sync[line.rsplit("=", 1)[-1]] += 1
            continue
        if line.startswith("gpu-host: frame:"):
            swap = re.search(r"swap_ns=(\d+)", line)
            copy = re.search(r" seq=([1-9]\d*) state=(pending|retired|refused|drawn) ", line)
            if copy and (identifier := re.search(r"\bswap_id=(\d+)", line)):
                swap_ids[copy[1]] = identifier[1]
            if " state=reset " in line:
                resets += 1
                continue
            if " state=backpressure " in line:
                if not swap or swap[1] == "0":
                    raise SystemExit("Missing deferred swap timestamp")
                blocked[swap[1]] += 1
                continue
            if copy:
                if swap and swap[1] in blocked:
                    resubmitted.add(swap[1])
                {"pending": pending, "retired": retired, "refused": refused, "drawn": confirmed}[copy[2]].add(copy[1])
                if swap and copy[2] == "pending" and swap[1] in delayed:
                    pending_swaps[copy[1]] = swap[1]
            elif " state=pending " in line:
                raise SystemExit("Missing window copy sequence")
            if frames and " state=drawn result=0 " in line:
                shown += 1
                displayed.update(composed)
                visible_features.update(composed_features)
                if app_composed:
                    app_shown = True
                if swap and swap[1] in delayed:
                    recovered.add(swap[1])
            if " state=producer " in line:
                waiting += 1
                if swap:
                    delayed.add(swap[1])
            continue
        cb = re.match(r"gpu-host: cb (\d+) (\w+): seq \d+ .* ran ", line)
        if not cb:
            continue
        passes = re.findall(r"R(\d+x\d+)/(.*?):(\d+)d\b", line)
        if cb[2] in NATIVE_APPS or cb[2] in WIDGETS:
            for size, commands, count in passes:
                if not int(count):
                    continue
                if cb[2] == "MobileCal" and size == calendar_size and "{hakios_calendar}" in commands:
                    features["calendar"] += 1
                if cb[2] == "Maps" and tile_report and size == "1125x2436" and re.search(
                        r"\{Textured::texture_sRGB_blend_fragment\}[^{}]* t0=#\w+:(256x256|512x512)/f", commands):
                    features["streets"] += 1
                if cb[2] == "MobileTimer" and size == hand_size and "{hakios_stopwatch}" in commands:
                    features["stopwatch"] += 1
                if cb[2] == "Fitness" and size == "1125x2436" and fitness_history and re.search(
                        r"\{fragment_(?:emptycolor|fillcolor|capshadow)\}", commands):
                    features["fitness_history"] += 1
                if (cb[2] == "Fitness" and fitness_summary and size == "414x414" and
                        "{fragment_emptycolor}" in commands and "{fragment_sprite_shader}" in commands):
                    features["fitness_summary"] += 1
                if cb[2] == "FitnessWidget":
                    for shader in ("fragment_emptycolor", "fragment_fillcolor", "fragment_capshadow"):
                        if "{" + shader + "}" in commands:
                            features[shader] += 1
            names = {name for _, commands, count in passes if int(count)
                     for name in re.findall(r"\{([^{}]+)\}", commands) if name not in COPY_OR_CLEAR}
            if names:
                key = (cb[2], cb[1])
                native[key] += 1
                shaders.setdefault(key, set()).update(names)
            continue
        if cb[2] not in ("SpringBoard", "backboardd", "Weather"):
            continue
        if owners.setdefault(cb[2], cb[1]) != cb[1]:
            raise SystemExit(f"{cb[2]} restarted during this trace")
        for size, commands, count in passes:
            if not int(count):
                continue
            if cb[2] == "SpringBoard" and "{hakios_icon_shadow}" in commands:
                if not draws and f"s0,0+{match[1]}x{match[2]} " not in commands:
                    raise SystemExit("First completed draw does not match the validated mask")
                draws += 1
            if cb[2] == "SpringBoard" and size == page_size and "{hakios_page_indicator}" in commands:
                features["page_indicator"] += 1
            if cb[2] == "SpringBoard" and "{hakios_legibility}" in commands:
                legibility += 1
            if draws and cb[2] == "backboardd" and size == "1125x2436":
                frames += 1
                composed.update(native)
                composed_features.update(features)
                if forecast_draws["Weather"]:
                    app_composed = True
                break
            if size == published.get(cb[2]) and "{hakios_forecast}" in commands:
                forecast_draws[cb[2]] += 1
    if not draws or not frames or not shown:
        raise SystemExit(f"Incomplete trace: SpringBoard={draws} backboardd={frames} drawn={shown}")
    if adb:
        processes = subprocess.check_output([*adb, "ps -A -o PID,NAME"], text=True)
        for name, pid in owners.items():
            if interactive and name == "Weather":
                continue
            if not re.search(rf"^ *{pid} +libhakios16[.]so *$", processes, re.MULTILINE):
                raise SystemExit(f"{name} host process {pid} is no longer running")
    print(f"SpringBoard {draws} completed icon shadow draws, {match[3]} matching pixels in the first mask")
    if legibility:
        print(f"SpringBoard {legibility} additional legibility draws including calibration")
        print(validated_label or "No confirmed additional mask, native fallback possible")
    print(f"backboardd {frames} full-size command buffers, {shown} drawn presents")
    print(f"Writer synchronization: device={sync['device']} host={sync['host']} handoff={sync['handoff']}")
    receipts = {"late": late, "retired": retired, "refused": refused}
    for result, seq in copy_receipts(trace, swap_ids, unmatched):
        receipts[result].add(seq)
    outstanding = pending - late - retired - refused
    if adb and outstanding:
        command = """
cd files
sleep 0.25
tail -c 2097152 gpu-host.log | grep -E '^gpu-host: (late|retired|refused) copy:' || :
"""
        answers = subprocess.check_output([*adb, private(command)], text=True, errors="replace")
        for result, seq in copy_receipts(answers, swap_ids, unmatched):
            if seq in outstanding:
                receipts[result].add(seq)
    if unmatched:
        print("Window copy notices without matching swap:", *sorted(unmatched)[:32])
    if (confirmed | late) & (retired | refused) or retired & refused or confirmed & pending:
        raise SystemExit("Contradictory window copy results")
    unresolved = pending - late - retired - refused
    print(f"Window copies: {len(pending)} pending at deadline, {len(pending & late)} confirmed later, "
          f"{len(unresolved)} unconfirmed in trace")
    print(f"Retired without copy: {len(retired)} ({len(retired & pending)} after deadline), "
          f"refused: {len(refused)} ({len(refused & pending)} after deadline)")
    print(f"Before posting: {sum(blocked.values())} waits on {len(blocked)} swaps, "
          f"{len(resubmitted)} later posted, {len(blocked) - len(resubmitted)} not posted in trace, {stalls} stalls, {resets} resets")
    if merged or glass or copy_waits:
        print(f"Queue merges before dequeue: {sum(merged.values())}, on-glass timestamps: {len(glass)}")
        print(f"Extended copy waits: {len(copy_waits)}, longest {max(copy_waits.values(), default=0)/1000:.2f} ms, "
              f"{len(copy_waits.keys() & (confirmed | late))} confirmed")
    if unresolved:
        print("Unconfirmed sequences:", *sorted(unresolved, key=int)[:32])
    recovered.update(pending_swaps[key] for key in late & pending_swaps.keys())
    print(f"{waiting} producer wait timeouts on {len(delayed)} swaps, {len(recovered)} subsequently drawn")
    releases = surface_releases(trace)
    print(f"Deferred IOSurface memory: {releases['reclaimed_bytes']} bytes reclaimed, "
          f"{releases['outstanding_bytes']} bytes outstanding in trace")
    if surfaces := surface_totals(trace):
        print(f"IOSurface last sample: {surfaces['queued']} queued, {surfaces['completed']} released in total, "
              f"{surfaces['bytes']} bytes reclaimed, {surfaces['retained']} bytes pending")
    for name in ("SpringBoard", "Weather"):
        if forecast_draws[name]:
            print(f"{name} {forecast_draws[name]} forecast draws matching published {published[name]} IOSurface")
    for (name, pid), count in native.items():
        names = ", ".join(sorted(shaders[name, pid])[:5])
        print(f"{name} pid={pid} command buffers with draws={count} followed by display={(name, pid) in displayed} "
              f"shaders={names}")
    if (weather or (interactive and not verify_fitness)) and not app_shown:
        raise SystemExit("Missing Weather forecast draw, published IOSurface or subsequent composed frame")
    if interactive and not any(name in NATIVE_APPS for name, _ in displayed):
        raise SystemExit("Missing native app draw followed by composition and display")
    if interactive and ((not verify_fitness and not forecast_draws["SpringBoard"]) or unresolved or refused or resets):
        raise SystemExit("Check SpringBoard widget, unresolved or refused copies and display resets")
    if card_outline:
        print(card_outline)
    if fitness_window:
        print(fitness_window, "(window only)")
    if tile_report:
        print(tile_report)
    if features:
        print("Native passes:", *[f"{key}={count}" for key, count in features.items()])
    if fitness_summary:
        print(fitness_summary)
    if verify_summary and (not summary_presented or retired or blocked.keys() - resubmitted or
                           copy_waits.keys() - confirmed - late or delayed - recovered):
        raise SystemExit("Missing presented Fitness summary or incomplete swaps")
    if verify_fitness and (("fitness_summary" if verify_summary else "fitness_history") not in visible_features or
                           sum(name == "Fitness" for name, _ in native) != 1):
        raise SystemExit("Missing Fitness screen with visible rings, independent draw and subsequent display")
    if verify_native:
        missing = {"calendar", "streets", "fragment_emptycolor", "fragment_fillcolor", "fragment_capshadow"} - visible_features
        if missing:
            raise SystemExit("Missing native draws followed by composition: " + ", ".join(sorted(missing)))


def configure(args):
    adb = ["adb", "-s", args.serial, "shell", "-T"]
    if args.tiles:
        check_tiles(args.tiles)
    if args.verify_springboard or args.verify_weather or args.verify_interactive:
        return verify_springboard(adb, weather=args.verify_weather, interactive=args.verify_interactive,
                                  verify_native=args.verify_native, verify_fitness=args.verify_fitness, verify_summary=args.verify_summary)
    apk = next(line[8:] for line in subprocess.check_output([*adb, "pm path " + PACKAGE], text=True).splitlines()
               if line.startswith("package:/") and line.endswith("/base.apk"))
    libs = shlex.quote(str(Path(apk).parent / "lib/arm64"))
    if subprocess.run([*adb, "pidof " + PACKAGE], stdout=subprocess.DEVNULL).returncode == 0:
        raise RuntimeError("Stop HakiOS Desktop before testing")
    if args.enable == "off":
        subprocess.run([*adb, private("rm -f files/metal16/level files/metal16/small")], check=True)
        return
    if args.enable in ("weather", "interactive", "apps"):
        mode = subprocess.check_output([*adb, private("cat files/metal16/level 2>/dev/null || :")], text=True).strip()
        if mode not in ("weather", "interactive", "apps"):
            verify_springboard(adb, live=False)
    build_probe()
    if args.enable:
        if args.image:
            install_libraries(adb, args.image)
        checks = "\n".join(f'echo "{digest}  root/{path}" | sha256sum -c -' for path, digest in LIBRARIES.items())
        command = f"""
cd files
{checks}
"""
        subprocess.run([*adb, private(command)], check=True)
    host = """
export HOME=$PWD TMPDIR=$PWD/tmp XDG_CACHE_HOME=$PWD/.cache
socket=@hakios-metal16-$$
"$libs/libgpuhost.so" -v --mode 1125x2436 "$socket" > host.log 2>&1 </dev/null &
host=$!
for i in $(seq 1 400); do
    grep -q 'listening on' host.log && break
    kill -0 "$host" 2>/dev/null || break
    sleep 0.1
done
cat host.log
grep -q 'listening on' host.log
set -- --gpu "$socket"
"""
    if args.record:
        host = 'set -- --gpu-record "$PWD/session/adreno840.igdv"'
    command = f"""
cd files
test ! -L root
test "$(cat root/.hakios16)" = 20F66
test -f setup-by-script
libs={libs}
root=$PWD/root
bundle=$root/System/Library/Extensions/reims-graphics.bundle
probe=$root/usr/libexec/hakios-metal
shader=$root/usr/libexec/hakios-check.metallib
mkdir -p metal16/tmp
cd metal16
mkdir session
cleanup() {{
    if test -n "$host"; then
        for i in $(seq 1 20); do
            grep -q '^gpu-host: client 1 gone' host.log && break
            kill -0 "$host" 2>/dev/null || break
            sleep 0.05
        done
        kill "$host" 2>/dev/null || true
        wait "$host" || true
        grep -E '^gpu-host: (client .* (opened|gone)|quiesced|pipeline refused)|^.*translator refused' host.log | tail -8 | cut -c1-230
    fi
    for file in "$probe" "$shader"; do
        if test -f session/installed && ! test -e "session/${{file##*/}}"; then rm -f "$file"; fi
    done
    if test -f session/replaced; then
        mv -T "$bundle" session/installed-bundle || return
    fi
    if test -d session/original; then mv -T session/original "$bundle" || return; fi
    rm -rf session
}}
trap cleanup EXIT
tar -xf - -C session
unzip -q -d session {shlex.quote(apk)} 'assets/gpu16/*'
driver=session/assets/gpu16/reims-graphics.bundle
test -s "$driver/reims-graphics"
test ! -L "$bundle"
if ! cmp -s "$driver/reims-graphics" "$bundle/reims-graphics" || ! cmp -s "$driver/Info.plist" "$bundle/Info.plist"; then
    if test -d "$bundle"; then mv -T "$bundle" session/original; fi
    mv -T "$driver" "$bundle"
    touch session/replaced
fi
touch session/installed
for file in "$probe" "$shader"; do
    mv -nT "session/${{file##*/}}" "$file"
    test ! -e "session/${{file##*/}}"
done
mkdir session/scratch
{'export M2V_SMALL_FLOOR=1' if args.small else ''}
{host}
timeout -k 3 90 "$libs/libhakios16.so" --root "$root" --scratch "$PWD/session/scratch" --panel-port 0 "$@" /usr/libexec/hakios-metal {args.level} {args.enable or ""}
"""
    with tempfile.TemporaryFile() as stream:
        with tarfile.open(fileobj=stream, mode="w", format=tarfile.GNU_FORMAT) as archive:
            for path in (OUT / "hakios-metal", OUT / "hakios-check.metallib"):
                archive.add(path, arcname=path.name)
            if args.record:
                archive.add(SRC / "gpu/record/adreno840.igdv", arcname="adreno840.igdv")
        stream.seek(0)
        result = subprocess.run([*adb, private(command)],
                                stdin=stream, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    print(result.stdout.decode(errors="replace"), flush=True)
    passed = all(f"metal16 PASS {level} ".encode() in result.stdout for level in range(1, args.level + 1))
    if args.enable:
        passed = passed and b"metal16 QuartzCore inplace_copy_lph ready" in result.stdout
    if args.enable == "interactive":
        passed = passed and b"verified 7 ActivityRingsUI descriptors" in result.stdout
    if result.returncode or not passed:
        raise SystemExit(result.returncode or 1)

    if args.enable in ("springboard", "weather", "interactive", "apps"):
        install_shadow(adb, args.enable == "interactive")
        if args.tiles:
            install_tiles(adb, args.tiles)
        elif args.clear_tiles:
            subprocess.run([*adb, private("rm -f files/root/private/var/idroid/streets.mbtiles")], check=True)
    if args.enable:
        command = f"""
cd files/metal16
{'touch small' if args.small else 'rm -f small'}
echo {args.enable} > level.next
mv -fT level.next level
"""
        subprocess.run([*adb, private(command)], check=True)
        print(f"Next Desktop boot: {args.enable}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--serial", required=True)
    verify = parser.add_mutually_exclusive_group()
    verify.add_argument("--verify-springboard", action="store_true")
    verify.add_argument("--verify-weather", action="store_true")
    verify.add_argument("--verify-interactive", action="store_true")
    verify.add_argument("--verify-native", action="store_true")
    verify.add_argument("--verify-fitness", action="store_true")
    verify.add_argument("--verify-summary", action="store_true")
    parser.add_argument("--level", type=int, choices=range(1, 5), default=4)
    parser.add_argument("--record", action="store_true")
    parser.add_argument("--small", action="store_true")
    tiles = parser.add_mutually_exclusive_group()
    tiles.add_argument("--tiles", type=Path, help="Install offline raster MBTiles with center metadata")
    tiles.add_argument("--clear-tiles", action="store_true")
    parser.add_argument("--image", type=Path, help="Use verified Metal libraries from an iOS 16.5 APFS image")
    parser.add_argument("--enable", choices=("off", "compositor", "springboard", "weather", "interactive", "apps"))
    args = parser.parse_args()
    args.verify_interactive |= args.verify_native or args.verify_fitness or args.verify_summary
    if (args.tiles or args.clear_tiles) and args.enable != "interactive":
        parser.error("Use --tiles or --clear-tiles with --enable interactive")
    if (args.verify_springboard or args.verify_weather or args.verify_interactive) and (
            args.enable or args.record or args.small or args.image or args.level != 4):
        parser.error("Use a verification option alone with --serial")
    if args.record and args.level != 1:
        parser.error("Device recordings only support --level 1")
    if args.enable and (args.record or args.level != 4):
        parser.error("Enabling Desktop Metal requires all four live checks")
    if args.image and args.enable in (None, "off"):
        parser.error("Specify --enable with --image")
    configure(args)
