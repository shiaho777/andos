import argparse
from dataclasses import dataclass, replace
from random import Random


WIDTH = 64
HEIGHT = 40


@dataclass(frozen=True)
class Plane:
    x: int
    y: int
    width: int
    height: int
    content: int

    def pixel(self, x, y):
        return 1 + (self.content + (x - self.x) * 3 + (y - self.y) * 7) % 255


def scenes(seed, frames):
    rng = Random(seed)
    planes = [Plane(0, 0, WIDTH, HEIGHT, 12), Plane(4, 4, 10, 9, 87), None, None]
    for n in range(frames):
        if n and n % 113 == 0:
            planes = [None] * 4
        elif n:
            i = 0 if n % 37 == 0 else rng.randrange(1, 4)
            p = planes[i]
            if i == 0:
                planes[i] = Plane(0, 0, WIDTH, HEIGHT, rng.randrange(255))
            elif p is None:
                planes[i] = Plane(rng.randrange(-5, WIDTH), rng.randrange(-5, HEIGHT),
                                  rng.randrange(4, 24), rng.randrange(4, 20), rng.randrange(255))
            elif n % 13 == 0:
                planes[i] = None
            elif n % 7 == 0:
                planes[i] = replace(p, content=(p.content + 1) % 255)
            else:
                planes[i] = replace(p, x=p.x + rng.randint(-6, 6), y=p.y + rng.randint(-6, 6))
        yield tuple(planes)


def reference(scene):
    pixels = bytearray(WIDTH * HEIGHT)
    for y in range(HEIGHT):
        for x in range(WIDTH):
            for p in reversed(scene):
                if p and p.x <= x < p.x + p.width and p.y <= y < p.y + p.height:
                    pixels[y * WIDTH + x] = p.pixel(x, y)
                    break
    return pixels


def coverage(p):
    rows = [0] * HEIGHT
    if p:
        x0, x1 = max(0, p.x), min(WIDTH, p.x + p.width)
        if x1 > x0:
            span = ((1 << (x1 - x0)) - 1) << x0
            for y in range(max(0, p.y), min(HEIGHT, p.y + p.height)):
                rows[y] = span
    return rows


def repaint(pixels, old, new):
    if old is None:
        dirty = [(1 << WIDTH) - 1] * HEIGHT
    else:
        dirty = [0] * HEIGHT
        for before, after in zip(old, new):
            if before != after:
                dirty = [d | a | b for d, a, b in zip(dirty, coverage(before), coverage(after))]
    updated = 0
    for y, bits in enumerate(dirty):
        while bits:
            lowest = bits & -bits
            x = lowest.bit_length() - 1
            value = 0
            for p in new:
                if p and 0 <= x - p.x < p.width and 0 <= y - p.y < p.height:
                    value = p.pixel(x, y)
            pixels[y * WIDTH + x] = value
            bits ^= lowest
            updated += 1
    return updated


def replay(trace, buffers):
    previous = None
    contents = [None] * buffers
    naive = [bytearray([91]) * (WIDTH * HEIGHT) for _ in range(buffers)]
    tracked = [bytearray([91]) * (WIDTH * HEIGHT) for _ in range(buffers)]
    naive_errors = updates = 0
    for index, (scene, expected) in enumerate(trace):
        slot = index % buffers
        repaint(naive[slot], previous if contents[slot] is not None else None, scene)
        naive_errors += naive[slot] != expected
        updates += repaint(tracked[slot], contents[slot], scene)
        if tracked[slot] != expected:
            raise AssertionError(f"incorrect pixels on frame {index}, buffer {slot}")
        contents[slot] = previous = scene
    if buffers == 1 and naive_errors:
        raise AssertionError("single-buffer control diverged")
    total = len(trace) * WIDTH * HEIGHT
    print(f"{buffers} buffers, {len(trace)} frames, previous-frame mismatches {naive_errors}, "
          f"per-buffer mismatches 0, repainted {updates}/{total} pixels ({updates / total:.1%})")


def main():
    parser = argparse.ArgumentParser(description="Replay opaque layer changes against full-frame composition.")
    parser.add_argument("--seed", type=int, default=42)
    parser.add_argument("--frames", type=int, default=600)
    args = parser.parse_args()
    if args.frames < 1:
        parser.error("--frames must be positive")
    trace = [(scene, reference(scene)) for scene in scenes(args.seed, args.frames)]
    for buffers in (1, 2, 3):
        replay(trace, buffers)


if __name__ == "__main__":
    main()
