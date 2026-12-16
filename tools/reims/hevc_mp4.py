import subprocess


def clip():
    for frame in range(6):
        for plane in range(3):
            scale = 2 if plane else 1
            for y in range(0, 96, scale):
                for x in range(0, 176, scale):
                    block = y // 16 * 11 + x // 16
                    update = frame
                    while update and (update * 13 + 3) % 66 != block:
                        update -= 1
                    yield 24 + (block * (17 + plane * 6) + plane * 63 + update * 110) % 195


def make_hevc(path, ffmpeg, reordered=False):
    raw = bytes(clip())
    run = [ffmpeg, "-hide_banner", "-loglevel", "error", "-nostdin"]
    frames = "bframes=2:b-adapt=0:b-pyramid=0:scenecut=0" if reordered else "bframes=0"
    subprocess.run([*run, "-f", "rawvideo", "-pix_fmt", "yuv420p", "-s", "176x96", "-framerate", "30000/1001",
                    "-colorspace", "bt709", "-color_range", "tv", "-i", "pipe:0",
                    "-an", "-c:v", "libx265", "-tag:v", "hvc1", "-colorspace", "bt709",
                    "-x265-params", f"lossless=1:{frames}:info=0:log-level=error:aud=1:pools=none",
                    "-video_track_timescale", "30000", "-movie_timescale", "30000",
                    "-movflags", "+negative_cts_offsets", "-n", path],
                   input=raw, check=True)
    decoded = subprocess.check_output([*run, "-i", path, "-f", "rawvideo", "-pix_fmt", "yuv420p", "pipe:1"])
    if decoded != raw:
        raise ValueError("HEVC test frames did not round-trip exactly")
