#pragma once
#include "../../bsd/sys/hakios.reims.h"
#include <mach/mach_vm.h>
#include <kern/task.h>
#include <vm/vm_map.h>

static_assert(sizeof(HkReimsMailbox) <= HK_REIMS_SIZE, "mailbox");

enum : uint32_t {
	kReimsClient = 0x52474658,
	kReimsFeatures = 3,
	kReimsContext = 0x100,
	kReimsSubmit = 0x105,
	kReimsResourceIds = 0x106,
	kReimsDeviceInfo = 0x10b,
	kReimsContextSpan = 1u << 5,
};

class MiniReimsClient : public IOUserClient
{
	OSDeclareDefaultStructors(MiniReimsClient);

public:
	HkReimsMailbox *mailbox;
	uint64_t regionSize;
	vm_map_t owner;
	mach_vm_address_t window;
	IOLock *lock;
	bool closed;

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
	HkReimsMailbox *mailbox;
	uint64_t regionSize;
	uint32_t claimed;

public:
	void connectReims();
	IOReturn newUserClient(task_t, void *, UInt32, OSDictionary *, IOUserClient **) override;
};

OSDefineMetaClassAndStructors(IOAcceleratorES, IOService);

void
IOAcceleratorES::connectReims()
{
	int enabled = 0;
	if (!PE_parse_boot_argn("hk_reims", &enabled, sizeof(enabled)) || enabled != 1) return;
	auto box = (HkReimsMailbox *)ml_io_map_unmappable(HK_REIMS_PA, HK_REIMS_SIZE, VM_WIMG_COPYBACK);
	if (!box || box->hello.magic != HK_REIMS_MAGIC || box->hello.version != HK_REIMS_VERSION ||
	    box->request || box->reply) return;
	regionSize = box->hello.regionSize;
	if (regionSize < 0x100000 || regionSize > (1ull << 32) || (regionSize & (regionSize - 1))) return;
	mailbox = box;
	setProperty("HakiOSReimsControl", kOSBooleanTrue);
}

IOReturn
IOAcceleratorES::newUserClient(task_t task, void *security, UInt32 type, OSDictionary *props,
    IOUserClient **handler)
{
	const bool rgfx = type == kReimsClient;
	if (!mailbox || (!rgfx && (type & 0xffff) != 1 && (type & 0xffff) != 5)) return kIOReturnUnsupported;
	auto client = OSTypeAlloc(MiniReimsClient);
	if (!client) return kIOReturnNoMemory;
	IOReturn result = kIOReturnNoResources;
	if (client->initWithTask(task, security, type, props) && (client->lock = IOLockAlloc()) &&
	    client->attach(this)) {
		if (client->start(this)) {
			if (!rgfx || !__atomic_exchange_n(&claimed, 1, __ATOMIC_ACQ_REL)) {
				client->owner = get_task_map(task);
				vm_map_reference(client->owner);
				client->regionSize = regionSize;
				client->mailbox = rgfx ? mailbox : nullptr;
				*handler = client;
				return kIOReturnSuccess;
			}
			client->stop(this);
			result = kIOReturnExclusiveAccess;
		}
		client->detach(this);
	}
	client->release();
	return result;
}

IOReturn
MiniReimsClient::clientClose()
{
	IOLockLock(lock);
	closed = true;
	IOLockUnlock(lock);
	if (!isInactive()) terminate();
	return kIOReturnSuccess;
}

void
MiniReimsClient::free()
{
	if (window) mach_vm_deallocate(owner, window, regionSize);
	if (owner) vm_map_deallocate(owner);
	if (lock) IOLockFree(lock);
	IOUserClient::free();
}

IOReturn
MiniReimsClient::externalMethod(uint32_t selector, IOExternalMethodArguments *args,
    IOExternalMethodDispatch *, OSObject *, void *)
{
	if (get_task_map(current_task()) != owner) return kIOReturnNotPermitted;
	if (args->asyncWakePort || (!mailbox && (args->structureInputDescriptor || args->structureOutputDescriptor)))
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
		if (args->scalarInputCount || args->scalarOutputCount || args->structureInputSize ||
		    !((selector == 0 && capacity == 0x40) || (selector == 2 && capacity == 0x218)))
			return kIOReturnUnsupported;
		bzero(args->structureOutput, capacity);
		if (!selector) memcpy((uint8_t *)args->structureOutput + 0x20, &regionSize, sizeof(regionSize));
		return kIOReturnSuccess;
	}
	switch (selector) {
	case kReimsFeatures:
	case kReimsDeviceInfo:
	case kReimsContext:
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
	uint32_t seq = mailbox->request + 1;
	__atomic_store_n(&mailbox->request, seq, __ATOMIC_RELEASE);
	uint64_t deadline;
	clock_interval_to_deadline(10, NSEC_PER_SEC, &deadline);
	while (__atomic_load_n(&mailbox->reply, __ATOMIC_ACQUIRE) != seq) {
		if (mach_absolute_time() >= deadline) {
			closed = true;
			return kIOReturnTimeout;
		}
		IOSleep(1);
	}
	if (m.result) return m.result;
	uint32_t bytes = m.bytes;
	if (m.selector != selector || m.outputs != args->scalarOutputCount || bytes > capacity) return kIOReturnBadMessageID;
	if (selector == kReimsFeatures) {
		if (m.outputs != 3 || m.words[2] != 1) return kIOReturnUnsupported;
		m.words[1] &= kReimsContextSpan;
	} else if (selector == kReimsContext) {
		if ((m.outputs != 5 && m.outputs != 6) || m.words[4] != regionSize) return kIOReturnBadArgument;
		if (!window && mach_vm_map(owner, &window, regionSize, 0, VM_FLAGS_ANYWHERE, IPC_PORT_NULL,
		    0, FALSE, VM_PROT_NONE, VM_PROT_NONE, VM_INHERIT_NONE) != KERN_SUCCESS)
			return kIOReturnNoSpace;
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
