#pragma once
#include <stdint.h>

#define HK_REIMS_PA 0x4d000000ull
#define HK_REIMS_NATIVE_PA 0x2f0000000ull
#define HK_REIMS_NATIVE_SIZE 0x200000u
#define HK_REIMS_SESSIONS 8
#define HK_REIMS_SIZE (HK_REIMS_SESSIONS * 0x8000u)
#define HK_REIMS_VERSION 4
#define HK_REIMS_DATA_PA 0x300000000ull
#define HK_REIMS_FIRST_BLOCK 0x400000ull
#define HK_REIMS_PAGE 0x4000u
#define HK_REIMS_MAX_BLOCKS 128
#define HK_REIMS_TEXTURE_DESC_BYTES 48
#define HK_REIMS_MAX_BYTES (128u << 20)
#define HK_REIMS_MAGIC 0x58464752u

enum {
	kReimsDoorbell = 0,
	kReimsFeatures = 3,
	kReimsContext = 0x100,
	kReimsAlloc = 0x101,
	kReimsFree = 0x102,
	kReimsQueueCreate = 0x103,
	kReimsQueueDestroy = 0x104,
	kReimsSubmit = 0x105,
	kReimsResourceIds = 0x106,
	kReimsWait = 0x107,
	kReimsDeviceInfo = 0x10b,
	kReimsEventExport = 10,
	kReimsEventImport = 11,
	kReimsTextureExport = 23,
	kReimsTextureImport = 24,
	kReimsTextureUnname = 0xfffc,
	kReimsEventPoll = 0xfffd,
	kReimsEventUnname = 0xfffe,
	kReimsDisconnect = 0xffff
};

struct HkReimsHello {
	uint32_t magic;
	uint32_t version;
	uint64_t regionSize;
};

struct HkReimsMessage {
	uint32_t slot;
	uint32_t selector;
	uint32_t inputs;
	uint32_t outputs;
	uint32_t bytes;
	uint32_t capacity;
	int32_t result;
	uint64_t event;
	uint64_t mapOffset;
	uint64_t mapSize;
	uint64_t words[16];
	uint8_t data[16384];
};

struct HkReimsMailbox {
	uint32_t request;
	uint32_t reply;
	struct HkReimsMessage message;
	uint64_t wakes;
};

struct HkReimsControl {
	struct HkReimsHello hello;
	struct HkReimsMailbox boxes[HK_REIMS_SESSIONS + 1];
};
