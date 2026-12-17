#pragma once
#include <cstdint>
#include <cstring>

namespace {
using Bytes = const uint8_t *;
enum Section : uint32_t {
    Libraries = 0, FunctionNames = 1, ComputeNames = 2, RenderNames = 3,
    Functions = 5, Computes = 6, Renders = 7
};

struct HKRecord {
    Bytes data = nullptr;
    NSUInteger size = 0;

    static HKRecord from(NSData *source) {
        return {static_cast<Bytes>(source.bytes), source.length};
    }

    uint32_t word(NSUInteger at = 0) const {
        if (at > size || size - at < 4) return UINT32_MAX;
        uint32_t value;
        memcpy(&value, data + at, sizeof(value));
        return value;
    }

    HKRecord tail(NSUInteger at) const {
        if (at >= size) return {};
        return {data + at, size - at};
    }

    bool table() const {
        uint32_t count = word();
        return count <= 65536 && 4 * (count + 1) <= size;
    }

    uint32_t offset(uint32_t index) const {
        if (!table() || index >= word()) return UINT32_MAX;
        uint32_t at = word(4 * (index + 1));
        return at >= 4 * (word() + 1) && at < size ? at : UINT32_MAX;
    }

    HKRecord field(uint32_t index) const {
        return tail(offset(index));
    }

    HKRecord item(uint32_t index) const {
        uint32_t start = offset(index);
        if (start == UINT32_MAX) return {};
        NSUInteger end = index + 1 < word() ? offset(index + 1) : size;
        if (end > size || start >= end) return {};
        return {data + start, end - start};
    }

    NSString *text() const {
        if (!size) return nil;
        Bytes end = static_cast<Bytes>(memchr(data, 0, std::min<NSUInteger>(size, 4097)));
        if (!end || end == data) return nil;
        return [[NSString alloc] initWithBytes:data length:end - data encoding:NSUTF8StringEncoding];
    }

    uint32_t property(uint8_t key) const {
        if (!size || 1u + 6u * data[0] > size) return UINT32_MAX;
        for (NSUInteger i = 0; i < data[0]; i++) {
            NSUInteger pos = 1 + i * 6;
            if (data[pos + 1] != 4) return UINT32_MAX;
            if (data[pos] == key) return word(pos + 2);
        }
        return UINT32_MAX;
    }

    bool reference() const {
        return word() == 2 && field(1).word() <= 1 && field(0).text() != nil;
    }

    bool scalarFields(unsigned limit) const {
        if (!size || data[0] > limit) return false;
        uint64_t keys = 0;
        NSUInteger pos = 1;
        for (unsigned i = 0; i < data[0]; ++i) {
            if (pos + 2 > size || data[pos] >= limit) return false;
            uint64_t key = uint64_t(1) << data[pos];
            if (keys & key) return false;
            keys |= key;
            unsigned width = data[pos + 1];
            if (width != 1 && width != 2 && width != 4 && width != 8) return false;
            pos += width + 2;
            if (pos > size) return false;
        }
        return true;
    }

    bool bindings(unsigned limit) const {
        if (!table() || word() > limit) return false;
        uint64_t seen = 0;
        for (uint32_t i = 0; i < word(); ++i) {
            HKRecord entry = item(i);
            if (!entry.scalarFields(32)) return false;
            uint32_t slot = entry.property(0);
            if (slot >= limit || (seen & (uint64_t(1) << slot))) return false;
            seen |= uint64_t(1) << slot;
        }
        return true;
    }

    bool render() const {
        if (!size || data[0] > 21 || size < 1 + 6u * data[0]) return false;
        uint32_t seen = 0;
        for (NSUInteger i = 0; i < data[0]; i++) {
            NSUInteger at = 1 + 6 * i;
            unsigned key = data[at];
            if (key > 20 || data[at + 1] != 4 || (seen & (1u << key))) return false;
            seen |= 1u << key;
            uint32_t value = word(at + 2);
            if (key == 9 || key == 10 || key == 12 || key == 16) continue;
            if (value < 1 + 6u * data[0] || value >= size) return false;
            HKRecord entry = tail(value);
            if (key == 0) {
                if (!entry.text()) return false;
            } else if (key == 1 || key == 2) {
                if (!entry.reference()) return false;
            } else if (key == 3) {
                if (!entry.scalarFields(2)) return false;
                for (unsigned j = 0; j < entry.data[0]; ++j) {
                    NSUInteger pos = 1 + j * 6;
                    if (entry.data[pos + 1] != 4 || !entry.tail(entry.word(pos + 2)).bindings(31))
                        return false;
                }
            } else if (key == 8) {
                if (!entry.bindings(8)) return false;
            } else if (key == 19 || key == 20) {
                if (entry.word() > 31 || 4 + 4 * entry.word() > entry.size) return false;
            } else return false;
        }
        return (seen & 2) != 0;
    }
};

NSDictionary<NSString *, NSNumber *> *indices(HKRecord table, uint32_t limit)
{
    if (!table.table()) return nil;
    NSMutableDictionary *result = [NSMutableDictionary dictionary];
    for (uint32_t i = 0; i < table.word(); ++i) {
        HKRecord entry = table.item(i);
        NSString *name = entry.field(1).text();
        uint32_t index = entry.field(0).word();
        if (!name || index >= limit || result[name]) return nil;
        result[name] = @(index);
    }
    return result;
}

MTLFunctionConstantValues *functionConstants(HKRecord table)
{
    if (!table.table() || table.word() > 4096) return nil;
    MTLFunctionConstantValues *values = [MTLFunctionConstantValues new];
    for (uint32_t i = 0; i < table.word(); ++i) {
        HKRecord entry = table.item(i);
        if (entry.size < 10 || (entry.data[0] != 2 && entry.data[0] != 3)) return nil;
        bool indexed = entry.data[0] == 3;
        if (indexed && (entry.data[1] || entry.data[2] != 4)) return nil;
        uint32_t index = indexed ? entry.word(3) : 0;
        HKRecord type = entry.tail(indexed ? 7 : 1);
        if (index > 65535 || type.size < 9 || type.data[0] != 2 || type.data[1] != 4 ||
            type.data[6] != 3) return nil;
        auto kind = static_cast<MTLDataType>(type.word(2));
        NSUInteger width;
        switch (kind) {
            case MTLDataTypeBool:
            case MTLDataTypeChar:
            case MTLDataTypeUChar: width = 1; break;
            case MTLDataTypeShort:
            case MTLDataTypeUShort:
            case MTLDataTypeHalf: width = 2; break;
            case MTLDataTypeInt:
            case MTLDataTypeUInt:
            case MTLDataTypeFloat: width = 4; break;
            default: return nil;
        }
        if (type.data[7] != width || type.size < width + 8) return nil;
        uint32_t value = 0;
        memcpy(&value, type.data + 8, width);
        [values setConstantValue:&value type:kind atIndex:index];
    }
    return values;
}
}
