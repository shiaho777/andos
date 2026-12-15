#pragma once

#include <math.h>
#include <stdbool.h>

typedef struct {
    double minimum;
    double maximum;
    double extent;
    bool elastic;
} ScrollRange;

typedef struct {
    double position;
    double velocity;
} ScrollAxis;

static inline double scrollLimit(ScrollRange range, double value)
{
    return fmax(range.minimum, fmin(range.maximum, value));
}

static inline double scrollDrag(ScrollRange range, double value)
{
    double edge = scrollLimit(range, value);
    if (value == edge || !range.elastic || range.extent <= 0) return edge;
    double distance = (value - edge) * 0.55;
    return edge + distance * range.extent / (range.extent + fabs(distance));
}

static inline double scrollDecay(double rate)
{
    if (!(rate > 0 && rate < 1)) rate = 0.998;
    return -1000 * log(rate);
}

static inline ScrollAxis scrollRelease(ScrollRange range, double position, double velocity)
{
    if (range.minimum == range.maximum) velocity = 0;
    if (position != scrollLimit(range, position)) velocity = 0;
    return (ScrollAxis){position, velocity};
}

static inline bool scrollAdvance(ScrollAxis *axis, ScrollRange range, double seconds, double decay)
{
    double position = axis->position;
    double velocity = axis->velocity;
    double edge = scrollLimit(range, position);
    if (position == edge) {
        double speed = exp(-decay * seconds);
        double next = position + velocity * (1 - speed) / decay;
        edge = scrollLimit(range, next);
        if (next == edge) {
            axis->position = next;
            axis->velocity = fabs(velocity * speed) < 5 ? 0 : velocity * speed;
            return axis->velocity != 0;
        }
        double remaining = 1 - (edge - position) * decay / velocity;
        seconds = fmax(0, seconds + log(remaining) / decay);
        velocity *= remaining;
        position = edge;
    }
    if (range.elastic) {
        double frequency = 16;
        double distance = position - edge;
        double c = velocity + frequency * distance;
        double damping = exp(-frequency * seconds);
        double displacement = (distance + c * seconds) * damping;
        double speed = (velocity - frequency * c * seconds) * damping;
        if (fabs(displacement) > 0.2 || fabs(speed) > 2) {
            axis->position = edge + displacement;
            axis->velocity = speed;
            return true;
        }
    }
    axis->position = edge;
    axis->velocity = 0;
    return false;
}
