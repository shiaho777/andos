#pragma once
#include <stddef.h>
#include <stdint.h>

static inline bool hevcMain420(const uint8_t *config, size_t length)
{
    return config && length >= 23 && config[0] == 1 && (config[1] & 0xdf) == 1 &&
           (config[16] & 3) == 1 && !(config[17] & 7) && !(config[18] & 7);
}

static inline int hevcType(const uint8_t *data, size_t size)
{
    if (!data || size < 3 || (data[0] & 0x81) || (data[1] & 0xf8) || !(data[1] & 7)) return -1;
    return data[0] >> 1;
}

struct HevcPicture {
    int slice = -1;

    bool accept(int type, bool initial)
    {
        if ((type >= 0 && type <= 9) || (type >= 16 && type <= 21)) {
            if (slice >= 0 && type != slice) return false;
            slice = type;
            return true;
        }
        return (type == 35 && initial) || type == 38 || type == 39 || type == 40;
    }

    bool randomAccess() const { return slice >= 16 && slice <= 21; }
};
