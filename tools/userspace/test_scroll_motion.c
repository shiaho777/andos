#include "ScrollMotion.h"
#include <assert.h>

static const ScrollRange list = {-12, 574, 486, true};

static void checkDrag(void)
{
    assert(scrollDrag(list, 57) == 57);
    double first = scrollDrag(list, -112);
    double second = scrollDrag(list, -212);
    assert(first < -12 && first > -112);
    assert(second < first && first - second < -12 - first);
    assert(scrollDrag(list, 674) > 574);
    assert(scrollDrag(list, 1e6) < list.maximum + list.extent);
    ScrollRange fixed = list;
    fixed.elastic = false;
    assert(scrollDrag(fixed, -200) == -12);
    assert(scrollDrag(fixed, 900) == 574);
    ScrollAxis fling = scrollRelease(fixed, 570, 900);
    assert(!scrollAdvance(&fling, fixed, .05, scrollDecay(.998)));
    assert(fling.position == 574 && fling.velocity == 0);
}

static void checkSpring(double position, double edge)
{
    ScrollAxis axis = scrollRelease(list, position, 1800);
    assert(axis.velocity == 0);
    double distance = fabs(position - edge);
    for (int i = 0; i < 60; i++) {
        bool moving = scrollAdvance(&axis, list, 1.0 / 60, scrollDecay(.998));
        double remaining = fabs(axis.position - edge);
        assert(remaining < distance);
        assert((axis.position - edge) * (position - edge) >= 0);
        if (!moving) break;
        distance = remaining;
    }
    assert(axis.position == edge && axis.velocity == 0);
}

static void checkRate(void)
{
    ScrollAxis slow = scrollRelease(list, 100, 420);
    ScrollAxis fast = slow;
    double decay = scrollDecay(.998);
    assert(scrollDecay(1) == decay && scrollDecay(NAN) == decay);
    assert(scrollAdvance(&slow, list, .25, decay));
    assert(scrollAdvance(&fast, list, .25, scrollDecay(.99)));
    assert(fast.position > 100 && fast.position < slow.position);
    assert(fast.velocity < slow.velocity && slow.velocity < 420);
    assert(!scrollAdvance(&slow, list, 3, decay));
    assert(slow.velocity == 0 && slow.position < 310);
}

static void checkTiming(double position, double speed)
{
    ScrollAxis a = scrollRelease(list, position, speed);
    ScrollAxis b = a;
    double decay = scrollDecay(.998);
    assert(scrollAdvance(&a, list, .2, decay));
    for (int i = 0; i < 12; i++) assert(scrollAdvance(&b, list, 1.0 / 60, decay));
    assert(fabs(a.position - b.position) < 1e-7);
    assert(fabs(a.velocity - b.velocity) < 1e-7);
    if (speed > 1000) {
        assert(a.position > list.maximum);
        assert(!scrollAdvance(&a, list, 2, decay));
        assert(a.position == list.maximum);
    }
}

int main(void)
{
    checkDrag();
    checkRate();
    checkSpring(-120, list.minimum);
    checkSpring(670, list.maximum);
    checkTiming(120, 800);
    checkTiming(520, 1800);
    ScrollRange empty = {0, 0, 200, false};
    ScrollAxis axis = scrollRelease(empty, 0, 5000);
    assert(!scrollAdvance(&axis, empty, .05, scrollDecay(.998)));
    assert(axis.position == 0);
    return 0;
}
