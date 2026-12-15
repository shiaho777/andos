#pragma once
#include <stdint.h>

#define HK_REIMS_PA 0x4d000000ull
#define HK_REIMS_SIZE 0x8000
#define HK_REIMS_VERSION 1
#define HK_REIMS_MAGIC 0x58464752u

struct HkReimsHello {
	uint32_t magic;
	uint32_t version;
	uint64_t regionSize;
};

struct HkReimsMessage {
	uint32_t selector;
	uint32_t inputs;
	uint32_t outputs;
	uint32_t bytes;
	uint32_t capacity;
	int32_t result;
	uint64_t words[16];
	uint8_t data[16384];
};

struct HkReimsMailbox {
	struct HkReimsHello hello;
	uint32_t request;
	uint32_t reply;
	struct HkReimsMessage message;
};
