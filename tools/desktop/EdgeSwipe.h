#pragma once
#include <cstdint>

struct EdgeSwipe {
  bool active = false, single = false, began = false, at_lift = false;
  uint64_t start = 0, last = 0;
  unsigned moves = 0, drops = 0;

  void begin(bool bottom, bool alone, uint64_t sample) {
    *this = {};
    active = bottom;
    single = alone;
    start = last = sample;
  }

  bool preserve(uint64_t sample, uint64_t now) const {
    return active && single && start && sample >= last && sample <= now &&
           now - sample < 1000000000 && sample - start < 1000000000;
  }

  bool needs_position(uint32_t phase, float dx, uint64_t sample, uint64_t now) const {
    return phase == 2 && began && !moves && sample > start && preserve(sample, now) &&
           (dx >= 0.1f || dx <= -0.1f);
  }

  void note(uint32_t phase, uint64_t sample, bool queued) {
    if (!active) return;
    if (sample > last) last = sample;
    if (!queued) ++drops;
    if (!phase) began = queued;
    if (phase == 1 && queued) ++moves;
    if (phase >= 2) active = false;
  }
};
