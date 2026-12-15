#include <CoreFoundation/CoreFoundation.h>
#include <mach/mach_time.h>
#include <objc/runtime.h>
#include <stdatomic.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

extern const void *_dyld_get_shared_cache_range(size_t *length);

struct metric {
	const char *name;
	_Atomic uint64_t total;
	_Atomic uint64_t maximum;
	_Atomic unsigned calls;
};

static mach_timebase_info_data_t clock_scale;
static uintptr_t cache_slide;
enum scan_phase {
	SCAN_APP_DIRECTORY,
	SCAN_EXECUTABLE_BUNDLE,
	SCAN_METADATA,
	SCAN_DATA_CONTAINER,
	SCAN_CONTAINER_REQUEST,
	SCAN_FRAMEWORKS,
	SCAN_BUNDLE_CONTAINERS,
	SCAN_APP_EXTENSIONS,
	SCAN_FRAMEWORK_EXTENSIONS,
	SCAN_BUNDLE_ENTRY,
	SCAN_BUNDLE_INFO,
	SCAN_BUNDLE_CONTENT,
	SCAN_DIRECTORY_ENUMERATION,
	SCAN_DIRECTORY_VISITOR,
	SCAN_METADATA_LOAD,
	SCAN_BUNDLE_RECORD,
	SCAN_VALIDATE_METADATA,
	SCAN_SIGNING_INFO,
};

static struct metric metrics[] = {
	[SCAN_APP_DIRECTORY] = {.name = "app-directory"},
	[SCAN_EXECUTABLE_BUNDLE] = {.name = "executable-bundle"},
	[SCAN_METADATA] = {.name = "metadata"},
	[SCAN_DATA_CONTAINER] = {.name = "data-container"},
	[SCAN_CONTAINER_REQUEST] = {.name = "container-request"},
	[SCAN_FRAMEWORKS] = {.name = "framework-locations"},
	[SCAN_BUNDLE_CONTAINERS] = {.name = "bundle-containers"},
	[SCAN_APP_EXTENSIONS] = {.name = "app-extensions"},
	[SCAN_FRAMEWORK_EXTENSIONS] = {.name = "framework-extensions"},
	[SCAN_BUNDLE_ENTRY] = {.name = "bundle-entry"},
	[SCAN_BUNDLE_INFO] = {.name = "bundle-info"},
	[SCAN_BUNDLE_CONTENT] = {.name = "bundle-content"},
	[SCAN_DIRECTORY_ENUMERATION] = {.name = "directory-enumeration"},
	[SCAN_DIRECTORY_VISITOR] = {.name = "directory-visitor"},
	[SCAN_METADATA_LOAD] = {.name = "metadata-load"},
	[SCAN_BUNDLE_RECORD] = {.name = "bundle-record"},
	[SCAN_VALIDATE_METADATA] = {.name = "validate-metadata"},
	[SCAN_SIGNING_INFO] = {.name = "signing-info"},
};

enum {
	REQUEST_PROFILE_CLASSES = 32,
	SLOW_CONTAINER_REQUESTS = 12,
};

struct failed_lookup {
	CFStringRef identifier;
	CFStringRef parent;
	CFTypeRef persona;
	unsigned long content_class;
	bool transient;
	uint64_t elapsed;
};

struct request_profile_class {
	uint64_t elapsed;
	uint64_t paired_elapsed;
	unsigned calls;
	unsigned failures;
	unsigned created;
	unsigned paired;
	unsigned transient_changes;
	unsigned with_parent;
	unsigned with_persona;
};

struct slow_container_request {
	uint64_t began;
	uint64_t elapsed;
	unsigned long content_class;
	bool create;
	bool transient;
	bool success;
	char identifier[128];
};

struct request_profile {
	uint64_t scan_cpu;
	uint64_t container_cpu;
	unsigned request_count;
	struct failed_lookup last_lookup;
	struct request_profile_class classes[REQUEST_PROFILE_CLASSES + 1][2];
	struct slow_container_request slow_requests[SLOW_CONTAINER_REQUESTS];
};

static _Thread_local struct request_profile *active_request_profile;

static void
clear_failed_lookup(struct failed_lookup *lookup)
{
	if (lookup->identifier != NULL) CFRelease(lookup->identifier);
	if (lookup->parent != NULL) CFRelease(lookup->parent);
	if (lookup->persona != NULL) CFRelease(lookup->persona);
	*lookup = (struct failed_lookup){0};
}

static void
record_slow_request(struct request_profile *profile, CFStringRef identifier, unsigned long content_class,
    bool create, bool transient, bool success, uint64_t began, uint64_t elapsed)
{
	if (elapsed < 100000) return;
	struct slow_container_request *shortest = &profile->slow_requests[0];
	for (unsigned index = 1; index < SLOW_CONTAINER_REQUESTS; index++) {
		struct slow_container_request *current = &profile->slow_requests[index];
		if (current->elapsed < shortest->elapsed) shortest = current;
	}
	if (elapsed <= shortest->elapsed) return;
	*shortest = (struct slow_container_request){began, elapsed, content_class, create, transient, success, "?"};
	if (identifier != NULL && CFGetTypeID(identifier) == CFStringGetTypeID() &&
	    !CFStringGetCString(identifier, shortest->identifier, sizeof(shortest->identifier), kCFStringEncodingUTF8)) {
		strcpy(shortest->identifier, "?");
	}
}

static void
report_request_profile(struct request_profile *profile)
{
	char cpu_line[128];
	int cpu_used = snprintf(cpu_line, sizeof(cpu_line), "ls-thread-cpu: scan_us=%llu container_us=%llu\n",
	    (unsigned long long)profile->scan_cpu, (unsigned long long)profile->container_cpu);
	if (cpu_used > 0 && (size_t)cpu_used < sizeof(cpu_line)) write(STDERR_FILENO, cpu_line, (size_t)cpu_used);
	for (unsigned cls = 0; cls <= REQUEST_PROFILE_CLASSES; cls++) {
		for (unsigned create = 0; create <= 1; create++) {
			struct request_profile_class *stats = &profile->classes[cls][create];
			if (stats->calls == 0) continue;
			char line[320];
			int used = snprintf(line, sizeof(line), "ls-containers: class=%u create=%u calls=%u failed=%u created=%u "
			    "parent=%u persona=%u paired=%u transient_changes=%u elapsed_us=%llu paired_us=%llu\n", cls, create, stats->calls,
			    stats->failures, stats->created, stats->with_parent, stats->with_persona, stats->paired,
			    stats->transient_changes, (unsigned long long)stats->elapsed,
			    (unsigned long long)stats->paired_elapsed);
			write(STDERR_FILENO, line, (size_t)used);
		}
	}
	for (unsigned index = 0; index < SLOW_CONTAINER_REQUESTS; index++) {
		const struct slow_container_request *request = &profile->slow_requests[index];
		if (request->elapsed == 0) continue;
		char line[320];
		int used = snprintf(line, sizeof(line), "ls-container-latency: id=%s class=%lu create=%d transient=%d success=%d "
		    "began_us=%llu elapsed_us=%llu\n", request->identifier, request->content_class, request->create,
		    request->transient, request->success, (unsigned long long)request->began, (unsigned long long)request->elapsed);
		if (used > 0 && (size_t)used < sizeof(line)) write(STDERR_FILENO, line, (size_t)used);
	}
	clear_failed_lookup(&profile->last_lookup);
	free(profile);
}

static uint64_t
clock_us(void)
{
	return mach_absolute_time() * clock_scale.numer / clock_scale.denom / 1000;
}

static uint64_t
thread_cpu_us(void)
{
	return clock_gettime_nsec_np(CLOCK_THREAD_CPUTIME_ID) / 1000;
}

static void
record(enum scan_phase index, uint64_t elapsed)
{
	struct metric *metric = &metrics[index];
	atomic_fetch_add_explicit(&metric->total, elapsed, memory_order_relaxed);
	uint64_t maximum = atomic_load_explicit(&metric->maximum, memory_order_relaxed);
	while (elapsed > maximum && !atomic_compare_exchange_weak_explicit(&metric->maximum, &maximum,
	    elapsed, memory_order_relaxed, memory_order_relaxed)) {}
	atomic_fetch_add_explicit(&metric->calls, 1, memory_order_relaxed);
}

static void
report_scan(const char *phase, uint64_t began)
{
	char line[1792];
	int used = snprintf(line, sizeof(line), "ls-scan: %s at %llu, after %llu us", phase,
	    (unsigned long long)clock_us(), (unsigned long long)(clock_us() - began));
	for (unsigned i = 0; i < sizeof(metrics) / sizeof(metrics[0]); i++) {
		const struct metric *metric = &metrics[i];
		if (used < 0 || (size_t)used >= sizeof(line) - 1) return;
		int added = snprintf(line + used, sizeof(line) - (size_t)used, " %s=%u/%llu/%llu", metric->name,
		    atomic_load_explicit(&metric->calls, memory_order_relaxed),
		    (unsigned long long)atomic_load_explicit(&metric->total, memory_order_relaxed),
		    (unsigned long long)atomic_load_explicit(&metric->maximum, memory_order_relaxed));
		if (added < 0 || (size_t)added >= sizeof(line) - (size_t)used - 1) return;
		used += added;
	}
	line[used++] = '\n';
	write(STDERR_FILENO, line, (size_t)used);
}

static BOOL (*original_scan)(id, SEL, id *);
static BOOL (*original_directory)(id, SEL, id, id *);
static BOOL (*original_bundle)(id, SEL, id, id, id *);
static id (*original_metadata)(id, SEL);
static id (*original_data)(id, SEL, id, BOOL, BOOL, BOOL *, id *);
static void *(*original_container)(id, SEL, id, id, unsigned long, id, BOOL, BOOL, BOOL *, id *);
static BOOL (*original_frameworks)(id, SEL, id *);
static BOOL (*original_bundle_containers)(id, SEL, unsigned long, id *, BOOL *);
static BOOL (*original_app_extensions)(id, SEL, id, id, id *);
static BOOL (*original_framework_extensions)(id, SEL, id, id *);
static id (*original_bundle_entry)(id, SEL, id, id, id *);
static id (*original_bundle_info)(id, SEL, id, id, id *);
static BOOL (*original_bundle_content)(id, SEL, id, id, id, id, id *);
typedef BOOL (^directory_visitor)(id, unsigned char);
static id (*original_enumerate_directory)(id, SEL, id, BOOL, directory_visitor);
static id (*original_bundle_record)(id, SEL, id *);
static BOOL (*original_validate_metadata)(id, SEL, id *);
static id (*original_signing_info)(id, SEL, BOOL, BOOL, BOOL, BOOL, BOOL, id *);
static Ivar info_plist_subset_ivar;

static BOOL
scan(id self, SEL selector, id *error)
{
	struct request_profile *previous = active_request_profile;
	struct request_profile *profile = previous == NULL ? calloc(1, sizeof(*profile)) : NULL;
	if (profile != NULL) active_request_profile = profile;
	uint64_t began = clock_us();
	report_scan("begin", began);
	uint64_t cpu_began = profile == NULL ? 0 : thread_cpu_us();
	BOOL result = original_scan(self, selector, error);
	if (profile != NULL) profile->scan_cpu = thread_cpu_us() - cpu_began;
	report_scan(result ? "done" : "failed", began);
	active_request_profile = previous;
	if (profile != NULL) report_request_profile(profile);
	return result;
}

static BOOL
directory(id self, SEL selector, id url, id *error)
{
	uint64_t began = clock_us();
	BOOL result = original_directory(self, selector, url, error);
	record(SCAN_APP_DIRECTORY, clock_us() - began);
	report_scan("directory", began);
	return result;
}

static BOOL
bundle(id self, SEL selector, id item, id parent, id *error)
{
	uint64_t began = clock_us();
	BOOL result = original_bundle(self, selector, item, parent, error);
	record(SCAN_EXECUTABLE_BUNDLE, clock_us() - began);
	return result;
}

static id
metadata(id self, SEL selector)
{
	bool cold = active_request_profile != NULL && info_plist_subset_ivar != NULL &&
	    object_getIvar(self, info_plist_subset_ivar) == nil;
	uint64_t began = clock_us();
	id result = original_metadata(self, selector);
	uint64_t elapsed = clock_us() - began;
	record(SCAN_METADATA, elapsed);
	if (cold) record(SCAN_METADATA_LOAD, elapsed);
	return result;
}

static id
enumerate_directory(id self, SEL selector, id url, BOOL ignore_links, directory_visitor visitor)
{
	if (active_request_profile == NULL || visitor == NULL) {
		return original_enumerate_directory(self, selector, url, ignore_links, visitor);
	}
	__block uint64_t callback_total = 0;
	uint64_t began = clock_us();
	id result = original_enumerate_directory(self, selector, url, ignore_links, ^BOOL(id item, unsigned char type) {
		uint64_t callback_start = clock_us();
		BOOL keep_going = visitor(item, type);
		uint64_t elapsed = clock_us() - callback_start;
		callback_total += elapsed;
		record(SCAN_DIRECTORY_VISITOR, elapsed);
		return keep_going;
	});
	uint64_t elapsed = clock_us() - began;
	record(SCAN_DIRECTORY_ENUMERATION, elapsed > callback_total ? elapsed - callback_total : 0);
	return result;
}

static id
bundle_record(id self, SEL selector, id *error)
{
	uint64_t began = clock_us();
	id result = original_bundle_record(self, selector, error);
	record(SCAN_BUNDLE_RECORD, clock_us() - began);
	return result;
}

static BOOL
validate_metadata(id self, SEL selector, id *error)
{
	uint64_t began = clock_us();
	BOOL result = original_validate_metadata(self, selector, error);
	record(SCAN_VALIDATE_METADATA, clock_us() - began);
	return result;
}

static id
signing_info(id self, SEL selector, BOOL validate_resources, BOOL authorize_online,
    BOOL ignore_cached, BOOL check_trust_cache, BOOL skip_profile_id_validation, id *error)
{
	uint64_t began = clock_us();
	id result = original_signing_info(self, selector, validate_resources, authorize_online, ignore_cached,
	    check_trust_cache, skip_profile_id_validation, error);
	record(SCAN_SIGNING_INFO, clock_us() - began);
	return result;
}

static id
data_container(id self, SEL selector, id item, BOOL create, BOOL temporary, BOOL *created, id *error)
{
	uint64_t began = clock_us();
	id result = original_data(self, selector, item, create, temporary, created, error);
	record(SCAN_DATA_CONTAINER, clock_us() - began);
	return result;
}

static void *
container(id self, SEL selector, id identifier, id parent, unsigned long type, id persona,
    BOOL transient, BOOL create, BOOL *created, id *error)
{
	struct request_profile *profile = active_request_profile;
	uint64_t cpu_began = profile == NULL ? 0 : thread_cpu_us();
	uint64_t began = clock_us();
	void *result = original_container(self, selector, identifier, parent, type, persona, transient, create, created, error);
	uint64_t elapsed = clock_us() - began;
	if (profile != NULL) profile->container_cpu += thread_cpu_us() - cpu_began;
	record(SCAN_CONTAINER_REQUEST, elapsed);
	if (profile != NULL) {
		unsigned request = ++profile->request_count;
		if (request <= 3 || request % 64 == 0 || elapsed >= 100000) {
			char line[200];
			int length = snprintf(line, sizeof(line),
			    "mcm-client: pid=%d request=%u class=%lu create=%d at=%llu end=%llu\n", getpid(), request,
			    type, create != 0, (unsigned long long)began, (unsigned long long)(began + elapsed));
			if (length > 0 && (size_t)length < sizeof(line)) write(STDERR_FILENO, line, (size_t)length);
		}
		record_slow_request(profile, (CFStringRef)identifier, type, create != 0, transient != 0, result != NULL, began, elapsed);
		unsigned class_index = type < REQUEST_PROFILE_CLASSES ? (unsigned)type : REQUEST_PROFILE_CLASSES;
		struct request_profile_class *stats = &profile->classes[class_index][create != 0];
		stats->calls++;
		stats->elapsed += elapsed;
		stats->with_parent += parent != nil;
		stats->with_persona += persona != nil;
		if (result == NULL) stats->failures++;
		else if (created != NULL && *created) stats->created++;
		struct failed_lookup *lookup = &profile->last_lookup;
		if (create && result != NULL && lookup->identifier != NULL && identifier != nil &&
		    lookup->content_class == type &&
		    lookup->persona == (CFTypeRef)persona && CFEqual(lookup->identifier, (CFTypeRef)identifier) &&
		    ((lookup->parent == NULL && parent == nil) || (lookup->parent != NULL && parent != nil &&
		    CFEqual(lookup->parent, (CFTypeRef)parent)))) {
			stats->paired++;
			stats->paired_elapsed += lookup->elapsed;
			stats->transient_changes += lookup->transient != (transient != 0);
		}
		clear_failed_lookup(lookup);
		if (!create && result == NULL && identifier != nil &&
		    CFGetTypeID((CFTypeRef)identifier) == CFStringGetTypeID() &&
		    (parent == nil || CFGetTypeID((CFTypeRef)parent) == CFStringGetTypeID())) {
			lookup->identifier = CFStringCreateCopy(kCFAllocatorDefault, (CFStringRef)identifier);
			lookup->parent = parent == nil ? NULL : CFStringCreateCopy(kCFAllocatorDefault, (CFStringRef)parent);
			lookup->persona = persona == nil ? NULL : CFRetain((CFTypeRef)persona);
			lookup->content_class = type;
			lookup->transient = transient != 0;
			lookup->elapsed = elapsed;
		}
	}
	return result;
}

static BOOL
frameworks(id self, SEL selector, id *error)
{
	uint64_t began = clock_us();
	BOOL result = original_frameworks(self, selector, error);
	record(SCAN_FRAMEWORKS, clock_us() - began);
	return result;
}

static BOOL
bundle_containers(id self, SEL selector, unsigned long content_class, id *error, BOOL *ignored_error)
{
	uint64_t began = clock_us();
	BOOL result = original_bundle_containers(self, selector, content_class, error, ignored_error);
	record(SCAN_BUNDLE_CONTAINERS, clock_us() - began);
	return result;
}

static BOOL
app_extensions(id self, SEL selector, id bundle, id container, id *error)
{
	uint64_t began = clock_us();
	BOOL result = original_app_extensions(self, selector, bundle, container, error);
	record(SCAN_APP_EXTENSIONS, clock_us() - began);
	return result;
}

static BOOL
framework_extensions(id self, SEL selector, id bundle, id *error)
{
	uint64_t began = clock_us();
	BOOL result = original_framework_extensions(self, selector, bundle, error);
	record(SCAN_FRAMEWORK_EXTENSIONS, clock_us() - began);
	return result;
}

static id
bundle_entry(id self, SEL selector, id bundle, id container, id *error)
{
	uint64_t began = clock_us();
	id result = original_bundle_entry(self, selector, bundle, container, error);
	record(SCAN_BUNDLE_ENTRY, clock_us() - began);
	return result;
}

static id
bundle_info(id self, SEL selector, id bundle, id container, id *error)
{
	uint64_t began = clock_us();
	id result = original_bundle_info(self, selector, bundle, container, error);
	record(SCAN_BUNDLE_INFO, clock_us() - began);
	return result;
}

static BOOL
bundle_content(id self, SEL selector, id bundle, id container, id set, id entry, id *error)
{
	uint64_t began = clock_us();
	BOOL result = original_bundle_content(self, selector, bundle, container, set, entry, error);
	record(SCAN_BUNDLE_CONTENT, clock_us() - began);
	return result;
}

static IMP
hook(const char *name, const char *selector, BOOL class_method, uintptr_t expected, IMP replacement)
{
	Class cls = objc_getClass(name);
	if (cls == Nil) return NULL;
	SEL command = sel_registerName(selector);
	Method method = class_method ? class_getClassMethod(cls, command) : class_getInstanceMethod(cls, command);
	if (method == NULL || (uintptr_t)method_getImplementation(method) != expected + cache_slide) return NULL;
	return method_setImplementation(method, replacement);
}

__attribute__((constructor))
static void
start_profile(void)
{
	const char *name = getprogname();
	size_t length;
	const void *cache = _dyld_get_shared_cache_range(&length);
	if (name == NULL || strcmp(name, "lsd") != 0 || cache == NULL || mach_timebase_info(&clock_scale) != 0) return;
	cache_slide = (uintptr_t)cache - 0x180000000UL;
	original_scan = (void *)hook("MIFilesystemScanner", "performScanWithError:", NO, 0x1b116c274UL, (IMP)scan);
	original_directory = (void *)hook("MIFilesystemScanner", "_scanAppsDirectory:withError:", NO, 0x1b116b480UL, (IMP)directory);
	original_bundle = (void *)hook("MILaunchServicesDatabaseGatherer", "scanExecutableBundle:inContainer:withError:",
	    NO, 0x1b1199220UL, (IMP)bundle);
	original_metadata = (void *)hook("MIBundle", "infoPlistSubset", NO, 0x1b116677cUL, (IMP)metadata);
	original_data = (void *)hook("MIDataContainer", "dataContainerForExecutableBundle:createIfNeeded:temporary:created:error:",
	    YES, 0x1b11a0638UL, (IMP)data_container);
	original_container = (void *)hook("MIContainer", "_copyContainerForIdentifier:parentIdentifier:ofContentClass:forPersona:transient:create:created:error:",
	    YES, 0x1b1160444UL, (IMP)container);
	original_frameworks = (void *)hook("MIFilesystemScanner", "_scanFrameworksLocationsWithError:",
	    NO, 0x1b116bcdcUL, (IMP)frameworks);
	original_bundle_containers = (void *)hook("MIFilesystemScanner",
	    "_scanBundleContainersWithClass:withError:ignoredErrorOccurredOnOneOrMoreItems:",
	    NO, 0x1b116be38UL, (IMP)bundle_containers);
	original_app_extensions = (void *)hook("MILaunchServicesDatabaseGatherer",
	    "_scanAppExtensionsInBundle:inBundleContainer:withError:", NO, 0x1b11986a4UL, (IMP)app_extensions);
	original_framework_extensions = (void *)hook("MILaunchServicesDatabaseGatherer",
	    "scanAppExtensionsInFrameworkBundle:withError:", NO, 0x1b11995dcUL, (IMP)framework_extensions);
	original_bundle_entry = (void *)hook("MILaunchServicesDatabaseGatherer", "entryForBundle:inContainer:withError:",
	    YES, 0x1b1198170UL, (IMP)bundle_entry);
	original_bundle_info = (void *)hook("MILaunchServicesDatabaseGatherer", "fetchInfoForBundle:inContainer:withError:",
	    YES, 0x1b1198390UL, (IMP)bundle_info);
	original_bundle_content = (void *)hook("MILaunchServicesDatabaseGatherer",
	    "_scanBundle:inContainer:addingToBundleSet:enumeratingEntry:withError:", NO, 0x1b1198bb4UL, (IMP)bundle_content);
	original_enumerate_directory = (void *)hook("MIFileManager", "enumerateURLsForItemsInDirectoryAtURL:ignoreSymlinks:withBlock:",
	    NO, 0x1b11902fcUL, (IMP)enumerate_directory);
	original_bundle_record = (void *)hook("MIInstalledInfoGatherer", "bundleRecordWithError:", NO, 0x1b1172fc8UL, (IMP)bundle_record);
	original_validate_metadata = (void *)hook("MIBundle", "validateBundleMetadataWithError:", NO, 0x1b1169430UL,
	    (IMP)validate_metadata);
	original_signing_info = (void *)hook("MIExecutableBundle",
	    "codeSigningInfoByValidatingResources:performingOnlineAuthorization:ignoringCachedSigningInfo:checkingTrustCacheIfApplicable:skippingProfileIDValidation:error:",
	    NO, 0x1b1183314UL, (IMP)signing_info);
	if (original_metadata != NULL) {
		Ivar ivar = class_getInstanceVariable(objc_getClass("MIBundle"), "_infoPlistSubset");
		if (ivar != NULL && ivar_getOffset(ivar) == 16) info_plist_subset_ivar = ivar;
	}
	char line[192];
	int used = snprintf(line, sizeof(line), "ls-scan: active hooks=%d%d%d%d%d%d%d%d%d%d%d%d%d enumeration=%d record=%d validation=%d plist=%d signing=%d\n",
	    original_scan != NULL,
	    original_directory != NULL, original_bundle != NULL, original_metadata != NULL, original_data != NULL,
	    original_container != NULL, original_frameworks != NULL, original_bundle_containers != NULL,
	    original_app_extensions != NULL, original_framework_extensions != NULL, original_bundle_entry != NULL,
	    original_bundle_info != NULL, original_bundle_content != NULL, original_enumerate_directory != NULL,
	    original_bundle_record != NULL, original_validate_metadata != NULL, info_plist_subset_ivar != NULL,
	    original_signing_info != NULL);
	write(STDERR_FILENO, line, (size_t)used);
}
