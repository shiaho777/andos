#pragma once
#include "../../bsd/sys/hakios.reims.h"
#include <mach/mach_vm.h>
#include <kern/task.h>
#include <vm/vm_map.h>

static_assert(sizeof(HkReimsControl) <= HK_REIMS_SIZE, "mailbox");

enum : uint32_t {
	kReimsClient = 0x52474658,
	kReimsContextSpan = 1u << 5,
	kReimsSharedTextures = 1u << 21,
	kReimsSharedEvents = 1u << 6,
	kReimsSurfaceRetire = 9,
	kReimsSurfaceWrites = 0x10c,
};

class IOAcceleratorES;

class MiniReimsPort : public OSObject
{
	OSDeclareDefaultStructors(MiniReimsPort);

public:
	IOAcceleratorES *accelerator;
	uint64_t name;
	bool texture;
	bool init() override { return OSObject::init(); }
	void free() override;
};

OSDefineMetaClassAndStructors(MiniReimsPort, OSObject);

class MiniReimsClient : public IOUserClient
{
	OSDeclareDefaultStructors(MiniReimsClient);

public:
	IOAcceleratorES *accelerator;
	HkReimsMailbox *mailbox;
	bool native;
	uint64_t regionSize;
	vm_map_t owner;
	mach_vm_address_t window;
	IOLock *lock;
	bool closed;
	uint64_t completions;
	uint32_t idleWaits;
	void resetWaits();
	uint64_t context;
	uint64_t listenQueue;
	IOReturn textureMethod(uint32_t, IOExternalMethodArguments *);
	IOReturn eventMethod(uint32_t, IOExternalMethodArguments *);
	struct Grant {
		uint64_t offset;
		uint64_t size;
		IOMemoryMap *mapping;
	};
	Grant grants[HK_REIMS_MAX_BLOCKS];
	struct Write {
		MiniIOSurface *surface;
		uint64_t queue, seqno;
	};
	Write writes[HK_REIMS_MAX_BLOCKS];
	unsigned writeCount;
	IOReturn noteWrites(const void *, size_t);
	void retireWrites(uint64_t, uint64_t);
	uint64_t mappedBytes;
	unsigned mappedCount;
	bool contains(uint64_t, uint64_t) const;

	IOReturn grant(uint64_t, uint64_t);
	IOReturn revoke(uint64_t);
	IOReturn waitForCompletion(IOExternalMethodArguments *);

	IOReturn exchange();
	void disconnect();
	IOReturn clientClose() override;
	void free() override;
	IOReturn externalMethod(uint32_t, IOExternalMethodArguments *, IOExternalMethodDispatch *,
	    OSObject *, void *) override;
	IOReturn call(uint32_t, IOExternalMethodArguments *);
};

OSDefineMetaClassAndStructors(MiniReimsClient, IOUserClient);

class IOAcceleratorES : public IOService
{
	OSDeclareDefaultStructors(IOAcceleratorES);
	HkReimsControl *control;
	bool native;
	uint64_t regionSize;
	IOLock *sessions;
	IOLock *eventLock;
	vm_map_t owners[HK_REIMS_SESSIONS];
	bool retired[HK_REIMS_SESSIONS];

	IOReturn claim(MiniReimsClient *);

public:
	void connectReims();
	void unname(uint64_t, bool);
	void releaseSession(HkReimsMailbox *, bool);
	void free() override;
	IOReturn newUserClient(task_t, void *, UInt32, OSDictionary *, IOUserClient **) override;
};

OSDefineMetaClassAndStructors(IOAcceleratorES, IOService);

void
IOAcceleratorES::connectReims()
{
	int enabled = 0;
	if (!PE_parse_boot_argn("hk_reims", &enabled, sizeof(enabled)) || (enabled != 1 && enabled != 2)) return;
	native = enabled == 2;
	auto box = (HkReimsControl *)ml_io_map_unmappable(native ? HK_REIMS_NATIVE_PA : HK_REIMS_PA, HK_REIMS_SIZE, VM_WIMG_COPYBACK);
	if (!box || box->hello.magic != HK_REIMS_MAGIC || box->hello.version != HK_REIMS_VERSION ||
	    box->hello.regionSize <= HK_REIMS_FIRST_BLOCK) return;
	regionSize = box->hello.regionSize;
	if (regionSize > (1ull << 32) || (regionSize & (regionSize - 1))) return;
	for (const auto &slot : box->boxes) {
		if (slot.request || slot.reply || slot.wakes) return;
	}
	sessions = IOLockAlloc();
	eventLock = IOLockAlloc();
	if (!sessions || !eventLock) return;
	control = box;
	setProperty("MetalPluginName", "reims-graphics");
	setProperty("MetalPluginClassName", "RgfxMetalDevice");
	setProperty("HakiOSReimsControl", kOSBooleanTrue);
}

void
IOAcceleratorES::free()
{
	if (sessions) IOLockFree(sessions);
	if (eventLock) IOLockFree(eventLock);
	IOService::free();
}

IOReturn
IOAcceleratorES::claim(MiniReimsClient *client)
{
	IOLockLock(sessions);
	unsigned slot = HK_REIMS_SESSIONS;
	for (unsigned i = 0; i < HK_REIMS_SESSIONS; i++) {
		if (owners[i] == client->owner) {
			IOLockUnlock(sessions);
			return kIOReturnExclusiveAccess;
		}
		if (!owners[i] && !retired[i] && slot == HK_REIMS_SESSIONS) slot = i;
	}
	if (slot < HK_REIMS_SESSIONS) {
		owners[slot] = client->owner;
		client->mailbox = &control->boxes[slot];
		client->accelerator = this;
		retain();
	}
	IOLockUnlock(sessions);
	return client->mailbox ? kIOReturnSuccess : kIOReturnNoResources;
}

void
IOAcceleratorES::releaseSession(HkReimsMailbox *box, bool clean)
{
	unsigned slot = (unsigned)(box - control->boxes);
	IOLockLock(sessions);
	retired[slot] = !clean;
	owners[slot] = nullptr;
	IOLockUnlock(sessions);
}

IOReturn
IOAcceleratorES::newUserClient(task_t task, void *security, UInt32 type, OSDictionary *props,
    IOUserClient **handler)
{
	const bool rgfx = type == kReimsClient;
	if (!control || (!rgfx && (type & 0xffff) != 1 && (type & 0xffff) != 5)) return kIOReturnUnsupported;
	auto client = OSTypeAlloc(MiniReimsClient);
	if (!client) return kIOReturnNoMemory;
	IOReturn result = kIOReturnNoResources;
	if (client->initWithTask(task, security, type, props) && (client->lock = IOLockAlloc()) &&
	    client->attach(this)) {
		if (client->start(this)) {
			client->owner = get_task_map(task);
			vm_map_reference(client->owner);
			client->regionSize = regionSize;
			client->native = native;
			result = rgfx ? claim(client) : kIOReturnSuccess;
			if (result == kIOReturnSuccess) {
				*handler = client;
				return kIOReturnSuccess;
			}
			client->stop(this);
		}
		client->detach(this);
	}
	client->release();
	return result;
}

void
MiniReimsClient::disconnect()
{
	if (!mailbox) return;
	retireWrites(0, 0);
	for (auto &g : grants) {
		if (g.mapping) {
			g.mapping->unmap();
			OSSafeReleaseNULL(g.mapping);
		}
	}
	if (window) {
		mach_vm_deallocate(owner, window, regionSize);
		window = 0;
	}
	bool clean = false;
	if (!closed) {
		bzero(&mailbox->message, sizeof(mailbox->message));
		mailbox->message.selector = kReimsDisconnect;
		clean = exchange() == kIOReturnSuccess;
	}
	accelerator->releaseSession(mailbox, clean);
	mailbox = nullptr;
	OSSafeReleaseNULL(accelerator);
}

IOReturn
MiniReimsClient::clientClose()
{
	IOLockLock(lock);
	disconnect();
	closed = true;
	IOLockWakeup(lock, &completions, false);
	IOLockUnlock(lock);
	if (!isInactive()) terminate();
	return kIOReturnSuccess;
}

void
MiniReimsClient::free()
{
	disconnect();
	if (owner) vm_map_deallocate(owner);
	if (lock) IOLockFree(lock);
	IOUserClient::free();
}

bool
MiniReimsClient::contains(uint64_t offset, uint64_t size) const
{
	for (const auto &g : grants) {
		if (g.mapping && offset >= g.offset && size <= g.size && offset - g.offset <= g.size - size)
			return true;
	}
	return false;
}

IOReturn
MiniReimsClient::grant(uint64_t offset, uint64_t size)
{
	if (!size || offset < HK_REIMS_FIRST_BLOCK || size > regionSize || offset > regionSize - size ||
	    ((offset | size) & (HK_REIMS_PAGE - 1)) || size > HK_REIMS_MAX_BYTES - mappedBytes)
		return kIOReturnBadArgument;
	Grant *slot = nullptr;
	for (auto &g : grants) {
		if (!g.mapping) slot = &g;
		else if (offset < g.offset + g.size && g.offset < offset + size) return kIOReturnBadArgument;
	}
	if (!slot) return kIOReturnNoResources;
	auto memory = IOMemoryDescriptor::withAddressRange(HK_REIMS_DATA_PA + offset, size, kIODirectionOutIn, nullptr);
	if (!memory) return kIOReturnNoMemory;
	auto mapping = memory->createMappingInTask(current_task(), window + offset, kIOMapOverwrite | kIOMapCopybackCache);
	memory->release();
	if (!mapping) return kIOReturnVMError;
	*slot = {offset, size, mapping};
	mappedBytes += size;
	mappedCount++;
	return kIOReturnSuccess;
}

IOReturn
MiniReimsClient::revoke(uint64_t offset)
{
	for (auto &g : grants) {
		if (!g.mapping || g.offset != offset) continue;
		mach_vm_address_t address = window + offset;
		if (mach_vm_map(owner, &address, g.size, 0, VM_FLAGS_FIXED | VM_FLAGS_OVERWRITE, IPC_PORT_NULL,
		    0, FALSE, VM_PROT_NONE, VM_PROT_NONE, VM_INHERIT_NONE) != KERN_SUCCESS) return kIOReturnVMError;
		OSSafeReleaseNULL(g.mapping);
		mappedBytes -= g.size;
		mappedCount--;
		return kIOReturnSuccess;
	}
	return kIOReturnBadArgument;
}

void
MiniReimsClient::resetWaits()
{
	if (idleWaits >= 512) {
		int stats = 0;
		if (PE_parse_boot_argn("hk_reims_stats", &stats, sizeof(stats)) && stats)
			IOLog("MiniReims: context=%llu idle waits=%u\n", context, idleWaits);
	}
	idleWaits = 0;
}

IOReturn
MiniReimsClient::waitForCompletion(IOExternalMethodArguments *args)
{
	if (args->scalarInputCount != 1 || args->scalarOutputCount != 1 || args->structureInputSize ||
	    args->structureOutputSize || args->structureInputDescriptor || args->structureOutputDescriptor)
		return kIOReturnBadArgument;
	if (native) completions = __atomic_load_n(&mailbox->wakes, __ATOMIC_ACQUIRE);
	if (args->scalarInput[0] == completions) {
		uint64_t deadline;
		uint32_t interval = listenQueue ? 20 : 100;
		if (native) interval = idleWaits < 64 ? 2 : idleWaits < 96 ? 4 : idleWaits < 128 ? 8 : 16;
		clock_interval_to_deadline(interval, NSEC_PER_MSEC, &deadline);
		int result = IOLockSleepDeadline(lock, &completions, deadline, THREAD_ABORTSAFE);
		if (native && result == THREAD_TIMED_OUT && idleWaits != UINT32_MAX) idleWaits++;
	}
	if (closed) return kIOReturnNotOpen;
	if (native) completions = __atomic_load_n(&mailbox->wakes, __ATOMIC_ACQUIRE);
	if (!native && listenQueue && args->scalarInput[0] == completions) {
		auto &m = mailbox->message;
		bzero(&m, sizeof(m));
		m.selector = kReimsEventPoll;
		m.words[0] = listenQueue;
		if (auto result = exchange()) return result;
		if (m.words[0]) completions++;
	}
	if (args->scalarInput[0] == completions) return kIOReturnAborted;
	if (native) resetWaits();
	args->scalarOutput[0] = completions;
	return kIOReturnSuccess;
}

IOReturn
MiniReimsClient::noteWrites(const void *data, size_t size)
{
	const auto *words = (const uint64_t *)data;
	if (!words || size < 5 * sizeof(uint64_t) || !words[0] || !words[1] || words[2] > HK_REIMS_MAX_BLOCKS ||
	    size != (3 + 2 * words[2]) * sizeof(uint64_t)) return kIOReturnBadArgument;
	if (writeCount + words[2] > HK_REIMS_MAX_BLOCKS) return kIOReturnNoResources;
	for (unsigned i = 0; i < words[2]; i++) {
		uint64_t sid = words[4 + 2 * i];
		if (!contains(words[3 + 2 * i], 1) || !sid || sid > UINT32_MAX) return kIOReturnBadArgument;
	}
	for (unsigned i = 0; i < words[2]; i++) {
		auto *surface = MiniIOSurfaceCopy((uint32_t)words[4 + 2 * i]);
		if (!surface) continue;
		surface->beginMetalWrite();
		writes[writeCount++] = {surface, words[0], words[1]};
	}
	return kIOReturnSuccess;
}

void
MiniReimsClient::retireWrites(uint64_t queue, uint64_t seqno)
{
	unsigned kept = 0;
	for (unsigned i = 0; i < writeCount; i++) {
		const auto &w = writes[i];
		if (!queue || (w.queue == queue && w.seqno <= seqno)) {
			w.surface->endMetalWrite();
			MiniIOSurfaceDrop(w.surface);
		} else {
			writes[kept++] = w;
		}
	}
	writeCount = kept;
}

IOReturn
MiniReimsClient::externalMethod(uint32_t selector, IOExternalMethodArguments *args,
    IOExternalMethodDispatch *, OSObject *, void *)
{
	if (get_task_map(current_task()) != owner) return kIOReturnNotPermitted;
	if (args->asyncWakePort)
		return kIOReturnUnsupported;
	IOLockLock(lock);
	IOReturn result = closed ? kIOReturnNotOpen : call(selector, args);
	IOLockUnlock(lock);
	return result;
}

IOReturn
MiniReimsClient::call(uint32_t selector, IOExternalMethodArguments *args)
{
	auto input = args->structureInputDescriptor;
	auto output = args->structureOutputDescriptor;
	auto size = input ? input->getLength() : args->structureInputSize;
	auto capacity = output ? output->getLength() : args->structureOutputSize;
	if (!mailbox) {
		if (input || output || args->scalarInputCount || args->scalarOutputCount || args->structureInputSize ||
		    !((selector == 0 && capacity == 0x40) || (selector == 2 && capacity == 0x218)))
			return kIOReturnUnsupported;
		bzero(args->structureOutput, capacity);
		if (!selector) memcpy((uint8_t *)args->structureOutput + 0x20, &regionSize, sizeof(regionSize));
		return kIOReturnSuccess;
	}
	if (selector == kReimsSurfaceWrites) {
		if (!window || input || output || capacity || args->scalarInputCount || args->scalarOutputCount)
			return kIOReturnBadArgument;
		return noteWrites(args->structureInput, size);
	}
	if (selector == kReimsTextureExport || selector == kReimsTextureImport) {
		if (input || output || size || capacity != (selector == kReimsTextureImport ? HK_REIMS_TEXTURE_DESC_BYTES : 0u))
			return kIOReturnBadArgument;
		return textureMethod(selector, args);
	}
	if (selector != kReimsSubmit && (size || (capacity && selector != kReimsDeviceInfo)))
		return kIOReturnBadArgument;
	const uint64_t *in = args->scalarInput;
	switch (selector) {
	case kReimsFeatures:
	case kReimsDeviceInfo:
	case kReimsContext:
		break;
	case kReimsEventExport:
	case kReimsEventImport:
		return eventMethod(selector, args);
	case kReimsWait:
		return waitForCompletion(args);
	case kReimsSurfaceRetire:
		if (!window || args->scalarInputCount != 2 || args->scalarOutputCount || !in[0] || !in[1])
			return kIOReturnBadArgument;
		retireWrites(in[0], in[1]);
		return kIOReturnSuccess;
	case kReimsAlloc:
		if (mappedCount == HK_REIMS_MAX_BLOCKS) return kIOReturnNoResources;
		if (!window || args->scalarInputCount != 2 || args->scalarOutputCount != 1 ||
		    !args->scalarInput[0] || args->scalarInput[0] > HK_REIMS_MAX_BYTES - mappedBytes)
			return kIOReturnBadArgument;
		break;
	case kReimsFree:
		if (!window || args->scalarInputCount != 1 || args->scalarOutputCount) return kIOReturnBadArgument;
		if (auto result = revoke(args->scalarInput[0])) return result;
		break;
	case kReimsQueueCreate:
		if (args->scalarInputCount != 6 || args->scalarOutputCount != 1 || !in[0] ||
		    ((in[1] | in[2]) & 63) || in[3] < 16 || in[4] < 16 || in[3] > UINT32_MAX || in[4] > UINT32_MAX ||
		    (in[3] & (in[3] - 1)) || (in[4] & (in[4] - 1)) ||
		    !contains(in[1], 256 + in[3]) || !contains(in[2], 256 + in[4]) ||
		    (in[1] < in[2] + 256 + in[4] && in[2] < in[1] + 256 + in[3]))
			return kIOReturnBadArgument;
		break;
	case kReimsQueueDestroy:
		if (args->scalarInputCount != 1 || args->scalarOutputCount || !window) return kIOReturnBadArgument;
		if (in[0]) retireWrites(in[0], UINT64_MAX);
		if (in[0] == listenQueue) listenQueue = 0;
		break;
	case kReimsDoorbell:
		if (args->scalarInputCount != 1 || args->scalarOutputCount || (in[0] & 62) ||
		    !contains(in[0] & ~1ull, 256)) return kIOReturnBadArgument;
		break;
	case kReimsSubmit:
	case kReimsResourceIds:
		if (!window) return kIOReturnNotReady;
		break;
	default:
		return kIOReturnUnsupported;
	}
	auto &m = mailbox->message;
	if (args->scalarInputCount > 16 || args->scalarOutputCount > 16 ||
	    size > sizeof(m.data) || capacity > sizeof(m.data))
		return kIOReturnBadArgument;
	bzero(&m, sizeof(m));
	m.selector = selector;
	m.inputs = args->scalarInputCount;
	m.outputs = args->scalarOutputCount;
	m.bytes = (uint32_t)size;
	m.capacity = (uint32_t)capacity;
	if (args->scalarInputCount) memcpy(m.words, args->scalarInput, args->scalarInputCount * sizeof(uint64_t));
	if (input) {
		if (input->prepare() != kIOReturnSuccess) return kIOReturnVMError;
		auto copied = input->readBytes(0, m.data, size);
		input->complete();
		if (copied != size) return kIOReturnVMError;
	} else if (size) memcpy(m.data, args->structureInput, size);
	if (auto result = exchange()) return result;
	uint32_t bytes = m.bytes;
	if (m.selector != selector || m.outputs != args->scalarOutputCount || bytes > capacity) return kIOReturnBadMessageID;
	if (selector == kReimsAlloc) {
		uint64_t size = (args->scalarInput[0] + HK_REIMS_PAGE - 1) & ~(uint64_t)(HK_REIMS_PAGE - 1);
		if (m.mapOffset != m.words[0] || m.mapSize != size) return kIOReturnBadArgument;
		if (auto result = grant(m.mapOffset, size)) return result;
	} else if (native && (selector == kReimsDoorbell || selector == kReimsSubmit)) {
		if (idleWaits >= 64) IOLockWakeup(lock, &completions, false);
		resetWaits();
	} else if (selector == kReimsDoorbell) {
		completions++;
		IOLockWakeup(lock, &completions, false);
	} else if (selector == kReimsFeatures) {
		if (m.outputs != 3 || m.words[2] != 1) return kIOReturnUnsupported;
		m.words[1] &= kReimsContextSpan | kReimsSharedEvents | kReimsSharedTextures;
	} else if (selector == kReimsContext) {
		if ((m.outputs != 5 && m.outputs != 6) || m.words[4] != regionSize) return kIOReturnBadArgument;
		if (!window && mach_vm_map(owner, &window, regionSize, 0, VM_FLAGS_ANYWHERE, IPC_PORT_NULL,
		    0, FALSE, VM_PROT_NONE, VM_PROT_NONE, VM_INHERIT_NONE) != KERN_SUCCESS)
			return kIOReturnNoSpace;
		context = m.words[0];
		m.words[3] = window;
	}
	if (args->scalarOutputCount) memcpy(args->scalarOutput, m.words, args->scalarOutputCount * sizeof(uint64_t));
	if (output) {
		if (output->prepare() != kIOReturnSuccess) return kIOReturnVMError;
		auto copied = output->writeBytes(0, m.data, bytes);
		output->complete();
		if (copied != bytes) return kIOReturnVMError;
		args->structureOutputDescriptorSize = bytes;
	} else {
		if (bytes) memcpy(args->structureOutput, m.data, bytes);
		args->structureOutputSize = bytes;
	}
	return kIOReturnSuccess;
}

static IOReturn
reimsExchange(HkReimsMailbox *mailbox)
{
	uint32_t seq = mailbox->request + 1;
	__atomic_store_n(&mailbox->request, seq, __ATOMIC_RELEASE);
	uint64_t deadline;
	clock_interval_to_deadline(10, NSEC_PER_SEC, &deadline);
	while (__atomic_load_n(&mailbox->reply, __ATOMIC_ACQUIRE) != seq) {
		if (mach_absolute_time() >= deadline) {
			return kIOReturnTimeout;
		}
		IOSleep(1);
	}
	return mailbox->message.result;
}

IOReturn
MiniReimsClient::exchange()
{
	IOReturn result = reimsExchange(mailbox);
	if (result == kIOReturnTimeout) {
		closed = true;
		IOLockWakeup(lock, &completions, false);
	}
	return result;
}

void
IOAcceleratorES::unname(uint64_t name, bool texture)
{
	IOLockLock(eventLock);
	auto &box = control->boxes[HK_REIMS_SESSIONS];
	if (__atomic_load_n(&box.reply, __ATOMIC_ACQUIRE) == box.request) {
		bzero(&box.message, sizeof(box.message));
		box.message.selector = texture ? kReimsTextureUnname : kReimsEventUnname;
		box.message.event = name;
		reimsExchange(&box);
	}
	IOLockUnlock(eventLock);
}

static uint64_t reimsNextTexture;
static uint32_t reimsTextureCount;

IOReturn
MiniReimsClient::textureMethod(uint32_t selector, IOExternalMethodArguments *args)
{
	const bool exporting = selector == kReimsTextureExport;
	if (!context || args->scalarInputCount != (exporting ? 2u : 4u) ||
	    args->scalarOutputCount != (exporting ? 2u : 1u)) return kIOReturnBadArgument;
	const auto *in = args->scalarInput;
	if (in[0] != context || (in[1] >> 40) != context || !(in[1] & ((1ull << 40) - 1)))
		return kIOReturnBadArgument;
	MiniReimsPort *token = nullptr;
	if (exporting) {
		token = OSTypeAlloc(MiniReimsPort);
		if (!token || !token->init()) {
			OSSafeReleaseNULL(token);
			return kIOReturnNoMemory;
		}
		if (__atomic_add_fetch(&reimsTextureCount, 1, __ATOMIC_RELAXED) > 1024) {
			__atomic_sub_fetch(&reimsTextureCount, 1, __ATOMIC_RELAXED);
			token->release();
			return kIOReturnNoResources;
		}
		token->texture = true;
		token->accelerator = accelerator;
		accelerator->retain();
	} else {
		OSObject *object = nullptr;
		if (!in[2] || !in[3] || in[3] >= UINT32_MAX ||
		    copyObjectForPortNameInTask(current_task(), (mach_port_name_t)in[3], &object))
			return kIOReturnBadArgument;
		token = OSDynamicCast(MiniReimsPort, object);
		if (!token || !token->texture || token->accelerator != accelerator || !token->name) {
			OSSafeReleaseNULL(object);
			return kIOReturnBadArgument;
		}
	}
	const uint64_t name = exporting ? __atomic_add_fetch(&reimsNextTexture, 1, __ATOMIC_RELAXED) : token->name;
	auto &m = mailbox->message;
	bzero(&m, sizeof(m));
	m.selector = selector;
	m.inputs = exporting ? 3 : 4;
	m.outputs = 1;
	const uint32_t bytes = exporting ? 0 : HK_REIMS_TEXTURE_DESC_BYTES;
	m.capacity = bytes;
	memcpy(m.words, in, (m.inputs - 1) * sizeof(uint64_t));
	m.words[m.inputs - 1] = name;
	IOReturn result = exchange();
	if (!result && (m.selector != selector || m.outputs != 1 || m.bytes != bytes))
		result = kIOReturnBadMessageID;
	if (result && exporting) token->name = name;
	if (!result) {
		args->scalarOutput[0] = m.words[0];
		if (exporting) {
			args->scalarOutput[1] = 0;
			if (!m.words[0]) {
				token->name = name;
				mach_port_name_t port = 0;
				result = copyPortNameForObjectInTask(current_task(), token, &port);
				if (!result && (!port || port == UINT32_MAX)) result = kIOReturnNoResources;
				if (!result) args->scalarOutput[1] = port;
			}
		} else {
			memcpy(args->structureOutput, m.data, bytes);
			args->structureOutputSize = bytes;
		}
	}
	token->release();
	return result;
}

IOReturn
MiniReimsClient::eventMethod(uint32_t selector, IOExternalMethodArguments *args)
{
	const bool exporting = selector == kReimsEventExport;
	if (!context || args->scalarInputCount != (exporting ? 3u : 4u) || args->scalarOutputCount != 2 ||
	    args->structureInputDescriptor || args->structureOutputDescriptor) return kIOReturnBadArgument;
	auto in = args->scalarInput;
	if (in[0] != context || (in[1] >> 40) != context || (in[2] >> 40) != context)
		return kIOReturnBadArgument;
	MiniReimsPort *event = nullptr;
	if (exporting) {
		event = OSTypeAlloc(MiniReimsPort);
		if (!event || !event->init()) {
			OSSafeReleaseNULL(event);
			return kIOReturnNoMemory;
		}
		event->texture = false;
		event->accelerator = accelerator;
		accelerator->retain();
	} else {
		OSObject *object = nullptr;
		if (!in[3] || in[3] >= UINT32_MAX ||
		    copyObjectForPortNameInTask(current_task(), (mach_port_name_t)in[3], &object))
			return kIOReturnBadArgument;
		event = OSDynamicCast(MiniReimsPort, object);
		if (!event || event->texture || event->accelerator != accelerator || !event->name) {
			OSSafeReleaseNULL(object);
			return kIOReturnBadArgument;
		}
	}
	auto &m = mailbox->message;
	bzero(&m, sizeof(m));
	m.selector = selector;
	m.event = event->name;
	m.inputs = 3;
	m.outputs = exporting ? 1 : 2;
	memcpy(m.words, in, 3 * sizeof(uint64_t));
	IOReturn result = exchange();
	if (!result && (m.selector != selector || m.outputs != (exporting ? 1u : 2u) ||
	    (!m.words[0] && (!m.event || (!exporting && m.event != event->name))))) result = kIOReturnBadMessageID;
	if (!result) {
		args->scalarOutput[0] = m.words[0];
		args->scalarOutput[1] = exporting ? 0 : m.words[1];
		if (!m.words[0]) {
			listenQueue = in[2];
			if (exporting) {
				event->name = m.event;
				mach_port_name_t port = 0;
				result = copyPortNameForObjectInTask(current_task(), event, &port);
				if (!result && (!port || port == UINT32_MAX)) result = kIOReturnNoResources;
				if (!result) args->scalarOutput[1] = port;
			}
		}
	}
	event->release();
	return result;
}

void
MiniReimsPort::free()
{
	if (name) accelerator->unname(name, texture);
	if (texture) __atomic_sub_fetch(&reimsTextureCount, 1, __ATOMIC_RELAXED);
	OSSafeReleaseNULL(accelerator);
	OSObject::free();
}
