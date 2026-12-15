#include <mach/mach_time.h>
#include <objc/message.h>
#include <objc/runtime.h>
#include <os/lock.h>
#include <stdint.h>
#include <stdio.h>
#include <time.h>
#include <unistd.h>

typedef void *xpc_object_t;
struct _xpc_type_s;
extern const struct _xpc_type_s _xpc_type_dictionary;
extern const struct _xpc_type_s *xpc_get_type(xpc_object_t object);
extern uint64_t xpc_dictionary_get_uint64(xpc_object_t dictionary, const char *key);

enum {
	MCM_SPAN_SLOTS = 256,
	MCM_COMMAND_BUCKETS = 64,
};

struct mcm_span {
	id reply;
	pid_t client;
	uint64_t command;
	uint64_t arrived;
	uint64_t execute_began;
	uint64_t execute_ended;
};

struct mcm_totals {
	uint64_t requests;
	uint64_t execute_samples;
	uint64_t elapsed;
	uint64_t before_execute;
	uint64_t execute;
	uint64_t before_reply;
	uint64_t reply;
};

enum mcm_query_phase {
	MCM_QUERY_PLAN,
	MCM_CONTAINER_FACTORY,
	MCM_CACHE_LOOKUP,
	MCM_CONTAINER_CREATE,
	MCM_CONTAINER_METADATA,
	MCM_QUERY_PHASE_COUNT,
};

struct mcm_phase_time {
	uint64_t calls;
	uint64_t wall;
	uint64_t cpu;
};

struct mcm_phase_start {
	uint64_t wall;
	uint64_t cpu;
};

static os_unfair_lock spans_lock = OS_UNFAIR_LOCK_INIT;
static struct mcm_span spans[MCM_SPAN_SLOTS];
static struct mcm_totals totals[MCM_COMMAND_BUCKETS];
static struct mcm_phase_time query_totals[MCM_QUERY_PHASE_COUNT];
static _Thread_local struct mcm_phase_time *active_query;
static uint64_t queries_profiled;
static bool profile_query_phases;
static mach_timebase_info_data_t mcm_clock;
static SEL command_reply;
static SEL client_identity;
static SEL posix_pid;
static void (*original_dispatch)(id, SEL, xpc_object_t, id, id);
static void (*original_send)(id, SEL);
static void (*original_query)(id, SEL);
static void (*original_create)(id, SEL);
static void (*original_set_protection)(id, SEL);
static id (*original_query_plan)(id, SEL, id, BOOL, id, id *);
static id (*original_container_factory)(id, SEL, id, BOOL, BOOL, id *);
static id (*original_cache_lookup)(id, SEL, id, id, id *);
static id (*original_container_create)(id, SEL, id, id *);
static id (*original_container_metadata)(id, SEL, id *);

static uint64_t
mcm_now(void)
{
	return mach_absolute_time() * mcm_clock.numer / mcm_clock.denom / 1000;
}

static struct mcm_phase_start
mcm_phase_begin(void)
{
	if (active_query == NULL) return (struct mcm_phase_start){0};
	struct mcm_phase_start start = {.wall = mcm_now()};
	start.cpu = clock_gettime_nsec_np(CLOCK_THREAD_CPUTIME_ID) / 1000;
	return start;
}

static void
mcm_phase_end(enum mcm_query_phase phase, struct mcm_phase_start start)
{
	if (start.wall == 0) return;
	uint64_t cpu = clock_gettime_nsec_np(CLOCK_THREAD_CPUTIME_ID) / 1000;
	struct mcm_phase_time *time = &active_query[phase];
	time->calls++;
	time->wall += mcm_now() - start.wall;
	if (start.cpu != 0 && cpu >= start.cpu) time->cpu += cpu - start.cpu;
}

static id
observe_query_plan(id self, SEL selector, id identifiers, BOOL is_group, id client, id *error)
{
	struct mcm_phase_start start = mcm_phase_begin();
	id result = original_query_plan(self, selector, identifiers, is_group, client, error);
	mcm_phase_end(MCM_QUERY_PLAN, start);
	return result;
}

static id
observe_container_factory(id self, SEL selector, id identity, BOOL create, BOOL links, id *error)
{
	struct mcm_phase_start start = mcm_phase_begin();
	id result = original_container_factory(self, selector, identity, create, links, error);
	mcm_phase_end(MCM_CONTAINER_FACTORY, start);
	return result;
}

static id
observe_cache_lookup(id self, SEL selector, id identity, id class_cache, id *error)
{
	struct mcm_phase_start start = mcm_phase_begin();
	id result = original_cache_lookup(self, selector, identity, class_cache, error);
	mcm_phase_end(MCM_CACHE_LOOKUP, start);
	return result;
}

static id
observe_container_create(id self, SEL selector, id identity, id *error)
{
	struct mcm_phase_start start = mcm_phase_begin();
	id result = original_container_create(self, selector, identity, error);
	mcm_phase_end(MCM_CONTAINER_CREATE, start);
	return result;
}

static id
observe_container_metadata(id self, SEL selector, id *error)
{
	struct mcm_phase_start start = mcm_phase_begin();
	id result = original_container_metadata(self, selector, error);
	mcm_phase_end(MCM_CONTAINER_METADATA, start);
	return result;
}

static struct mcm_span *
mcm_slot(id reply)
{
	uintptr_t address = (uintptr_t)reply;
	return &spans[((address >> 4) ^ (address >> 12)) & (MCM_SPAN_SLOTS - 1)];
}

static void
observe_dispatch(id self, SEL selector, xpc_object_t message, id context, id reply)
{
	uint64_t arrived = mcm_now();
	if (reply != nil && message != NULL && xpc_get_type(message) == &_xpc_type_dictionary) {
		id identity = ((id (*)(id, SEL))objc_msgSend)(context, client_identity);
		pid_t client = ((pid_t (*)(id, SEL))objc_msgSend)(identity, posix_pid);
		uint64_t command = xpc_dictionary_get_uint64(message, "Command");
		os_unfair_lock_lock(&spans_lock);
		*mcm_slot(reply) = (struct mcm_span){.reply = reply, .client = client, .command = command, .arrived = arrived};
		os_unfair_lock_unlock(&spans_lock);
	}
	original_dispatch(self, selector, message, context, reply);
}

static void
observe_execute(id self, SEL selector, void (*execute)(id, SEL))
{
	id reply = ((id (*)(id, SEL))objc_msgSend)(self, command_reply);
	struct mcm_span *slot = mcm_slot(reply);
	uint64_t began = mcm_now();
	os_unfair_lock_lock(&spans_lock);
	if (reply != nil && slot->reply == reply) slot->execute_began = began;
	os_unfair_lock_unlock(&spans_lock);
	execute(self, selector);
	uint64_t ended = mcm_now();
	os_unfair_lock_lock(&spans_lock);
	if (reply != nil && slot->reply == reply && slot->execute_began == began) slot->execute_ended = ended;
	os_unfair_lock_unlock(&spans_lock);
}

static void
observe_query(id self, SEL selector)
{
	if (!profile_query_phases || active_query != NULL) {
		observe_execute(self, selector, original_query);
		return;
	}
	struct mcm_phase_time phases[MCM_QUERY_PHASE_COUNT] = {0};
	active_query = phases;
	observe_execute(self, selector, original_query);
	active_query = NULL;
	struct mcm_phase_time snapshot[MCM_QUERY_PHASE_COUNT];
	os_unfair_lock_lock(&spans_lock);
	uint64_t queries = ++queries_profiled;
	for (unsigned i = 0; i < MCM_QUERY_PHASE_COUNT; i++) {
		query_totals[i].calls += phases[i].calls;
		query_totals[i].wall += phases[i].wall;
		query_totals[i].cpu += phases[i].cpu;
	}
	bool report = queries <= 3 || queries % 128 == 0;
	if (report) __builtin_memcpy(snapshot, query_totals, sizeof(snapshot));
	os_unfair_lock_unlock(&spans_lock);
	if (!report) return;
	static const char *const names[] = {"plan", "factory", "lookup", "create", "metadata"};
	for (unsigned i = 0; i < MCM_QUERY_PHASE_COUNT; i++) {
		char line[160];
		int length = snprintf(line, sizeof(line),
		    "mcm-query-phase: queries=%llu phase=%s calls=%llu wall_us=%llu cpu_us=%llu\n",
		    (unsigned long long)queries, names[i], (unsigned long long)snapshot[i].calls,
		    (unsigned long long)snapshot[i].wall, (unsigned long long)snapshot[i].cpu);
		if (length > 0 && (size_t)length < sizeof(line)) write(STDERR_FILENO, line, (size_t)length);
	}
}

static void
observe_create(id self, SEL selector)
{
	observe_execute(self, selector, original_create);
}

static void
observe_set_protection(id self, SEL selector)
{
	observe_execute(self, selector, original_set_protection);
}

static void
observe_send(id self, SEL selector)
{
	uint64_t send_began = mcm_now();
	struct mcm_span span = {0};
	os_unfair_lock_lock(&spans_lock);
	struct mcm_span *slot = mcm_slot(self);
	if (slot->reply == self) {
		span = *slot;
		*slot = (struct mcm_span){0};
	}
	os_unfair_lock_unlock(&spans_lock);
	original_send(self, selector);
	if (span.reply == nil || span.arrived > send_began) return;
	uint64_t sent = mcm_now();
	uint64_t elapsed = sent - span.arrived;
	uint64_t reply_time = sent - send_began;
	uint64_t before_execute = 0, execute_time = 0, before_reply = 0;
	if (span.execute_began >= span.arrived && span.execute_began <= send_began) {
		uint64_t execute_ended = span.execute_ended != 0 ? span.execute_ended : send_began;
		if (execute_ended > send_began) execute_ended = send_began;
		before_execute = span.execute_began - span.arrived;
		execute_time = execute_ended - span.execute_began;
		before_reply = send_began - execute_ended;
	}
	struct mcm_totals snapshot = {0};
	if (span.command < MCM_COMMAND_BUCKETS) {
		os_unfair_lock_lock(&spans_lock);
		struct mcm_totals *sum = &totals[span.command];
		sum->requests++;
		sum->execute_samples += span.execute_began != 0;
		sum->elapsed += elapsed;
		sum->before_execute += before_execute;
		sum->execute += execute_time;
		sum->before_reply += before_reply;
		sum->reply += reply_time;
		snapshot = *sum;
		os_unfair_lock_unlock(&spans_lock);
	}
	char line[320];
	if (snapshot.requests <= 3 || snapshot.requests % 64 == 0) {
		int length = snprintf(line, sizeof(line),
		    "mcm-totals: server=%d command=%llu calls=%llu executions=%llu total_us=%llu pre_us=%llu execute_us=%llu queue_us=%llu reply_us=%llu\n",
		    getpid(), (unsigned long long)span.command, (unsigned long long)snapshot.requests,
		    (unsigned long long)snapshot.execute_samples, (unsigned long long)snapshot.elapsed,
		    (unsigned long long)snapshot.before_execute, (unsigned long long)snapshot.execute,
		    (unsigned long long)snapshot.before_reply, (unsigned long long)snapshot.reply);
		if (length > 0 && (size_t)length < sizeof(line)) write(STDERR_FILENO, line, (size_t)length);
	}
	if (snapshot.requests <= 3 || snapshot.requests % 64 == 0 || elapsed >= 100000) {
		int length = snprintf(line, sizeof(line),
		    "mcm-server: server=%d client=%d command=%llu at=%llu end=%llu pre_us=%llu execute_us=%llu queue_us=%llu reply_us=%llu\n",
		    getpid(), span.client, (unsigned long long)span.command, (unsigned long long)span.arrived,
		    (unsigned long long)sent, (unsigned long long)before_execute, (unsigned long long)execute_time,
		    (unsigned long long)before_reply, (unsigned long long)reply_time);
		if (length > 0 && (size_t)length < sizeof(line)) write(STDERR_FILENO, line, (size_t)length);
	}
}

static Method
mcm_method(const char *class_name, const char *selector, uintptr_t expected)
{
	Class cls = objc_getClass(class_name);
	Method method = cls == Nil ? NULL : class_getInstanceMethod(cls, sel_registerName(selector));
	return method != NULL && (uintptr_t)method_getImplementation(method) == expected ? method : NULL;
}

static bool
mcm_start_query_phases(uintptr_t slide)
{
	Method plan = mcm_method("MCMCommandQuery", "_queryPlanWithIdentifiers:isGroupClass:clientIdentity:error:", 0x1c3f0eae4UL + slide);
	Method factory = mcm_method("MCMContainerFactory", "containerForContainerIdentity:createIfNecessary:updateLinks:error:", 0x1c3f25b04UL + slide);
	Method lookup = mcm_method("MCMContainerCache", "entryForContainerIdentity:classCache:error:", 0x1c3f2e934UL + slide);
	Method create = mcm_method("MCMContainerFactory", "_createContainerForContainerIdentity:error:", 0x1c3f26a1cUL + slide);
	Method metadata = mcm_method("MCMContainerCacheEntry", "metadataWithError:", 0x1c3f42728UL + slide);
	if (plan == NULL || factory == NULL || lookup == NULL || create == NULL || metadata == NULL) return false;
	original_query_plan = (void *)method_setImplementation(plan, (IMP)observe_query_plan);
	original_container_factory = (void *)method_setImplementation(factory, (IMP)observe_container_factory);
	original_cache_lookup = (void *)method_setImplementation(lookup, (IMP)observe_cache_lookup);
	original_container_create = (void *)method_setImplementation(create, (IMP)observe_container_create);
	original_container_metadata = (void *)method_setImplementation(metadata, (IMP)observe_container_metadata);
	return true;
}

void
hakios_mcm_trace_start(uintptr_t slide)
{
	Method dispatch = mcm_method("MCMCommandDispatcher", "dispatchMessage:context:reply:", 0x1c3f021ccUL + slide);
	Method send = mcm_method("MCMReply", "_send", 0x1c3f0ac94UL + slide);
	Method query = mcm_method("MCMCommandQuery", "execute", 0x1c3f0da80UL + slide);
	Method create = mcm_method("MCMCommandCreateOrLookupWithBundle", "execute", 0x1c3f16db4UL + slide);
	Method protection = mcm_method("MCMCommandSetDataProtection", "execute", 0x1c3f1f078UL + slide);
	if (dispatch == NULL || send == NULL || query == NULL || create == NULL || mach_timebase_info(&mcm_clock) != 0) return;
	command_reply = sel_registerName("reply");
	client_identity = sel_registerName("clientIdentity");
	posix_pid = sel_registerName("posixPID");
	profile_query_phases = mcm_start_query_phases(slide);
	original_dispatch = (void *)method_setImplementation(dispatch, (IMP)observe_dispatch);
	original_send = (void *)method_setImplementation(send, (IMP)observe_send);
	original_query = (void *)method_setImplementation(query, (IMP)observe_query);
	original_create = (void *)method_setImplementation(create, (IMP)observe_create);
	if (protection != NULL) original_set_protection = (void *)method_setImplementation(protection, (IMP)observe_set_protection);
	char line[96];
	int length = snprintf(line, sizeof(line), "mcm-server: attached pid=%d query_phases=%d set_protection=%d\n",
	    getpid(), profile_query_phases, protection != NULL);
	if (length > 0 && (size_t)length < sizeof(line)) write(STDERR_FILENO, line, (size_t)length);
}
