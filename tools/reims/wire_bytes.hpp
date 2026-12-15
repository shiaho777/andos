#pragma once
#include <cstdint>
#include <cstring>
#include <vector>
#include "reims_graphics_wire.h"

using Bytes = std::vector<uint8_t>;

template <typename T>
static T readValue(const uint8_t *bytes)
{
    T value;
    memcpy(&value, bytes, sizeof(value));
    return value;
}

template <typename T>
static void append(Bytes &bytes, const T &value)
{
    const auto *data = reinterpret_cast<const uint8_t *>(&value);
    bytes.insert(bytes.end(), data, data + sizeof(value));
}

template <typename... Fields>
static void encode(Bytes &ops, uint16_t tag, const Fields &...fields)
{
    constexpr uint32_t size = (sizeof(RgfxOpHeader) + ... + sizeof(Fields));
    static_assert(size % 8 == 0);
    append(ops, RgfxOpHeader{tag, 0, size});
    (append(ops, fields), ...);
}
