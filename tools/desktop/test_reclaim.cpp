#include <cassert>
#include <condition_variable>
#include <thread>
#include "iosurface.cpp"
#include "qos_nice.h"

namespace {
std::mutex waiting;
std::condition_variable changed;
std::atomic<bool> acknowledged, blocked, resume_work;
int ram;
constexpr uint64_t size = 16384;
}

namespace idroid {
void logf(const char*, ...) {}
const char* path::shm_dir() { return "/dev/null"; }
void shm::Lock::lock() {
  while (s_.exchange(1)) std::this_thread::yield();
}
void shm::Lock::unlock() { s_.store(0); }
void shm::wake_all(std::atomic<uint32_t>* word) {
  std::lock_guard hold(waiting);
  ++*word;
  changed.notify_all();
}
bool shm::wait_raw(std::atomic<uint32_t>* word, uint32_t seen, int64_t ns, bool*) {
  std::unique_lock hold(waiting);
  return changed.wait_for(hold, std::chrono::nanoseconds(ns < 0 ? 2000000000 : ns),
                          [&] { return word->load() != seen; });
}
int create_host_thread(pthread_t* t, const pthread_attr_t* attr, void* (*fn)(void*), void* arg) {
  return pthread_create(t, attr, fn, arg);
}
bool gpu::surface_ram(int* fd, uint64_t* bytes) {
  *fd = ram;
  *bytes = size;
  return true;
}
bool gpu::surface_gone(uint32_t) { return acknowledged.load(); }
}

extern "C" int __real_fallocate(int, int, off_t, off_t);
extern "C" int __wrap_fallocate(int fd, int flags, off_t start, off_t bytes) {
  blocked.store(true);
  while (!resume_work.load()) usleep(100);
  return __real_fallocate(fd, flags, start, bytes);
}

int main() {
  using namespace idroid;
  using namespace iosurface;
  using namespace qos_nice;
  constexpr uint32_t shell = kStateFrameBit | kStateFramePriorityBit | kStateShellMainBit;
  static_assert(effective_nice_delta(shell) == kGuestNiceFloor);
  static_assert(effective_nice_delta(shell | kStateBackgroundBit) == kNiceBackground);
  static_assert(effective_nice_delta(shell | kQosUserInitiated) == kNiceUserInitiated);
  static_assert(effective_nice_delta(kStateShellMainBit) == kNiceDefault);
  static_assert(effective_nice_delta(kStateFrameBit | kStateFramePriorityBit) == kNiceRealtime);
  static_assert(effective_nice_delta(kStateFrameBit) == kNiceUserInteractive);
  static_assert(effective_nice_delta(kStateFrameBit | kStateFramePriorityBit | kStateBackgroundBit) == kNiceBackground);
  static_assert(effective_nice_delta(kStateFrameBit | kStateFramePriorityBit | kQosUtility) == kNiceUtility);
  alarm(6);
  ram = memfd_create("surface-test", 0);
  assert(ram >= 0 && ftruncate(ram, size) == 0);
  auto* pixels = static_cast<unsigned char*>(mmap(nullptr, size, PROT_READ | PROT_WRITE, MAP_SHARED, ram, 0));
  assert(pixels != MAP_FAILED);
  pixels[0] = 77;
  g = new Table{};
  bool in_ram = true;
  uint64_t at = 0;
  assert(reserve_surface({}, size, size, in_ram, at) == 1 && in_ram && at == 0);
  assert(g->next_id == 2 && !g->s[1].used);
  g->s[0].on_gpu = true;
  start_reaper();
  for (;;) {
    shm::Hold hold(g->lock);
    if (g->worker) break;
  }
  drop_global(1);
  for (;;) {
    shm::Hold hold(g->lock);
    if (!g->initial[0]) break;
  }
  {
    shm::Hold hold(g->lock);
    assert(g->queued == 1 && g->pending == 1 && !find(1) && !ram_room(size, size, &at));
    assert(!blocked && pixels[0] == 77);
  }
  acknowledged.store(true);
  while (!blocked) usleep(100);
  {
    shm::Hold hold(g->lock);
    assert(!ram_room(size, size, &at) && g->retained == size);
    assert(g->completed == 0 && pixels[0] == 77);
  }
  resume_work.store(true);
  for (;;) {
    shm::Hold hold(g->lock);
    if (!g->pending) break;
  }
  {
    shm::Hold hold(g->lock);
    assert(g->retained == 0 && g->completed == 1 && pixels[0] == 0 && ram_room(size, size, &at));
    assert(at == 0);
  }
  assert(reserve_surface({}, size, size, in_ram, at) == 2 && in_ram && at == 0);
  assert(reserve_surface({}, size, size, in_ram, at) == 3 && !in_ram);
  pixels[0] = 61;
  retire_surface(0, 1, true, 0, true);
  assert(pixels[0] == 61);
  puts("PASS: QoS, acknowledgement, concurrent allocation, zeroing and stale retry");
  fflush(stdout);
  _exit(0);
}
