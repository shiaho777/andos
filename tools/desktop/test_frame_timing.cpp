#include "DisplayTiming.h"
#include "frame_hint.hpp"
#include "gpu_perf.hpp"
#include "swap_images.hpp"
#include <cassert>
#include <chrono>

namespace {
std::mutex gate;
std::condition_variable blocked;
std::vector<int64_t> work;
bool resume = false;
thread_local int32_t tid = 1;

int report(void*, int64_t duration) {
  std::unique_lock<std::mutex> hold(gate);
  assert(tid == 1);
  work.push_back(duration);
  blocked.notify_one();
  if (work.size() == 1)
    assert(blocked.wait_for(hold, std::chrono::seconds(3), [] { return resume; }));
  return 0;
}

void quiet(const char*, ...) {}
}

int main() {
  SwapImages images;
  bool certain = false;
  uint64_t target = 0;
  images.posted(101, 100, 500, 7001);
  images.posted(102, 200, 600, 7002);
  assert(images.image(250, 300, &target, &certain, 7001) == 101 && certain && target == 500);
  assert(images.image(260, 300, &target, &certain, 7001) == 0 && !certain && !target);
  assert(images.waiting() == 1);
  images.posted(103, 310, 700, 7003);
  assert(images.image(300, 320, &target, &certain, 7003) == 0 && !certain);
  assert(images.image(315, 320, &target, &certain, 7003) == 103 && certain && target == 700);
  assert(images.waiting() == 0);
  images.posted(104, 400, 800, 7004);
  images.posted(105, 450, 900, 7005);
  assert(images.image(460, 480, &target, &certain) == 104 && !certain && !target);
  images.refused(105);
  assert(!images.image(470, 480, &target, &certain, 7005) && !certain);
  static std::vector<int> cores{0, 1, 2, 3};
  static std::vector<int> priorities;
  GpuPerf::Seams perf{};
  perf.policies = [] { return std::vector<GpuPolicy>{}; };
  perf.allowed = [] { return cores; };
  perf.set_nice = [](int32_t, int value) { priorities.push_back(value); return 0; };
  setenv("HAKIOS_BALANCE_WORKERS", "compact", 1);
  setenv("HAKIOS_SUBMIT_PRIORITY", "frame", 1);
  GpuPerf placement(quiet, perf);
  assert(placement.place_thread(1, "m2v-submit"));
  assert(placement.place_thread(2, "rvg-lane-0x1000"));
  assert(placement.place_thread(3, "rvg-ring0-1"));
  assert(placement.place_thread(4, "rvg-queue-0x100"));
  assert(placement.place_thread(5, "reims-vgpu.wind"));
  assert(placement.place_thread(6, "gpu-client-1"));
  cores.push_back(4);
  assert(placement.place_thread(2, "rvg-lane-0x1000"));
  assert((priorities == std::vector<int>{-9, -6, -8, -6, -8, -6, -8}));
  cores.pop_back();
  priorities.clear();
  setenv("HAKIOS_BALANCE_WORKERS", "switch", 1);
  setenv("HAKIOS_SUBMIT_PRIORITY", "1", 1);
  GpuPerf switching(quiet, perf);
  assert(switching.place_thread(1, "m2v-submit"));
  assert(switching.place_thread(2, "rvg-refresh"));
  assert(switching.place_thread(3, "rvg-ring0-1"));
  assert(switching.place_thread(4, "rvg-lane-0x1000"));
  assert(switching.place_thread(5, "gpu-client-1"));
  assert((priorities == std::vector<int>{-10, -6, -8, -6, -4}));
  priorities.clear();
  setenv("HAKIOS_BALANCE_WORKERS", "display", 1);
  GpuPerf display(quiet, perf);
  assert(display.place_thread(1, "m2v-submit"));
  assert(display.place_thread(2, "rvg-lane-2"));
  assert(display.place_thread(3, "rvg-queue-0x100"));
  assert(display.place_thread(4, "reims-vgpu.wind"));
  assert(display.place_thread(5, "gpu-service"));
  assert(display.place_thread(6, "m2v-complete"));
  assert(display.place_thread(7, "gpu-client-1"));
  cores.push_back(4);
  assert(display.place_thread(2, "rvg-lane-2"));
  assert((priorities == std::vector<int>{-10, -7, -7, -8, -7, -8, -4, -8}));
  cores.pop_back();
  unsetenv("HAKIOS_BALANCE_WORKERS");
  unsetenv("HAKIOS_SUBMIT_PRIORITY");
  constexpr int64_t period = 16666667;
  constexpr int64_t start = 1000000000;
  assert(display_defer_copy(start, start - 980000000, start, period));
  assert(!display_defer_copy(start, start - 990000000, start, period));
  assert(!display_defer_copy(start, start, start - 500000000, period));
  assert(!display_defer_copy(start, start, 0, period));
  assert(!display_defer_copy(start, start + 1, start, period));
  assert(!display_defer_copy(start, start, start, 0));
  const int64_t limit = display_recovery_limit(start, start + 2 * period, period, 0);
  assert(limit == start + 5 * period);
  assert(display_recovery_limit(start, start + period, period, 0) == 0);
  assert(display_recovery_limit(start + 2 * period, start + 3 * period, period, limit) == limit);
  assert(display_recovery_limit(limit - period, limit, period, limit) == 0);
  assert(display_recovery_limit(start, start + 4 * period, period, limit) == 0);
  assert(display_recovery_limit(start, start + period, period / 2, limit) == 0);
  assert(display_recovery_limit(0, start, period, limit) == 0);
  assert(display_recovery_limit(start, start - period, period, limit) == 0);
  assert(display_recovery_limit(INT64_MAX - 2 * period, INT64_MAX, period, 0) == 0);

  tid = 99;
  FrameHint::Seams s;
  s.self = [] { return tid; };
  s.threads = [] { return std::vector<int32_t>{1, 99}; };
  s.thread_kind = [](int32_t) { return FrameHint::ThreadKind::kHost; };
  s.create = [](void* manager, const int32_t* ids, size_t count, int64_t) -> void* {
    if (count > 1) return nullptr;
    assert(count == 1 && ids[0] == 99);
    return manager;
  };
  s.update_target = [](void*, int64_t) { return 0; };
  s.report = report;
  s.close = [](void*) {};
  {
    FrameHint hint(quiet, s, &s);
    hint.configure_reports(true, true);
    hint.report(1000000, period);
    {
      std::unique_lock<std::mutex> hold(gate);
      assert(blocked.wait_for(hold, std::chrono::seconds(3), [] { return !work.empty(); }));
    }
    hint.report(2000000, period);
    hint.report(3000000, period);
    hint.report(1000000000, period);
    {
      std::lock_guard<std::mutex> hold(gate);
      resume = true;
    }
    blocked.notify_one();
  }
  assert((work == std::vector<int64_t>{1000000, 3000000}));
}
