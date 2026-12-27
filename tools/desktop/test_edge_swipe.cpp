#include "EdgeSwipe.h"
#include <initializer_list>
#include <cassert>

int main() {
  constexpr uint64_t start = 4250000000, end = start + 315000000;
  EdgeSwipe swipe;
  swipe.begin(true, true, start);
  assert(!swipe.needs_position(2, 0.6f, end, end));
  swipe.note(0, start, true);
  assert(swipe.preserve(start, start + 350000000));
  assert(swipe.needs_position(2, 0.6f, end, end + 350000000));
  assert(swipe.needs_position(2, -0.6f, end, end));
  assert(!swipe.needs_position(2, 0.01f, end, end));
  assert(!swipe.needs_position(1, 0.5f, end, end));
  assert(!swipe.needs_position(3, 0.5f, end, end));
  assert(!swipe.needs_position(2, 0.5f, start, end));
  assert(!swipe.preserve(end + 1, end));
  assert(!swipe.preserve(end, end + 1000000000));
  assert(!swipe.preserve(start + 1000000000, end + 1000000000));
  swipe.note(1, end - 5, true);
  assert(!swipe.preserve(start, end));
  assert(!swipe.needs_position(2, 0.5f, end, end));
  swipe.note(2, end, true);
  assert(!swipe.active && swipe.moves == 1 && !swipe.drops);
  for (bool bottom : {false, true}) {
    for (bool alone : {false, true}) {
      for (bool queued : {false, true}) {
        swipe.begin(bottom, alone, start);
        swipe.note(0, start, queued);
        swipe.note(1, end - 2, false);
        assert(swipe.needs_position(2, 0.7f, end, end) == (bottom && alone && queued));
        swipe.note(2, end, true);
        assert(!swipe.active && !swipe.moves);
        assert(swipe.drops == (bottom ? (queued ? 1u : 2u) : 0u));
      }
    }
  }
  for (unsigned samples = 0; samples <= 315; ++samples) {
    swipe.begin(true, true, start);
    swipe.note(0, start, true);
    for (unsigned j = 1; j <= samples; ++j) {
      uint64_t stamp = start + j * 1000000;
      assert(swipe.preserve(stamp, end + 600000000));
      swipe.note(1, stamp, true);
    }
    assert(swipe.needs_position(2, 0.5f, end, end) == (samples == 0));
    swipe.note(2, end, true);
    assert(swipe.moves == samples && !swipe.drops && !swipe.active);
  }
}
