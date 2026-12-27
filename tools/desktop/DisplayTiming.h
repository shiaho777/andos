#pragma once

#include <stdint.h>

enum {
  kDisplayShortCommit = 1u << 5,
  kDisplayTraceStages = 1u << 6,
  kDisplayOverlap = 1u << 7,
  kDisplayDeadline = 1u << 8,
  kDisplayDeadlineStages = 0x44534448,
  kDisplayStages = 0x54534448,
  kDisplayOverlapStages = 0x4f534448
};

static inline int display_matched_60(int64_t wait_ns, int matched) {
  return matched && wait_ns >= 1000000000LL / 61 && wait_ns <= 1000000000LL / 59;
}

static inline int display_defer_copy(uint64_t now, uint64_t queued, uint64_t stalled, uint64_t interval) {
  if (!queued || !stalled || now < queued || now < stalled || !interval || interval > 32000000) return 0;
  return now - queued < 1000000000 - interval && now - stalled < 500000000;
}

static inline int display_can_overlap(int64_t wait_ns, int matched, uint32_t flags) {
  return (flags & kDisplayOverlap) && !(flags & kDisplayShortCommit) &&
         display_matched_60(wait_ns, matched);
}

static inline int64_t display_commit_budget(int64_t wait_ns, int matched, uint32_t flags) {
  if ((flags & kDisplayShortCommit) && display_matched_60(wait_ns, matched))
    return wait_ns / 2;
  return wait_ns;
}

static inline int64_t display_deadline_limit(int64_t now, int64_t deadline, int64_t start,
                                             int64_t period, int64_t limit) {
  if (deadline <= now || deadline - now > period || !display_matched_60(period, 1))
    return limit;
  int64_t cutoff = deadline - period / 10;
  if (cutoff < start + period / 4) cutoff = start + period / 4;
  return cutoff < limit ? cutoff : limit;
}

static inline int64_t display_recovery_limit(int64_t previous, int64_t current,
                                              int64_t period, int64_t until) {
  if (!display_matched_60(period, 1) || previous <= 0 || current <= previous ||
      current - previous > 3 * period || current > INT64_MAX - 3 * period)
    return 0;
  if (current - previous > period + period / 2) return current + 3 * period;
  return current < until ? until : 0;
}
