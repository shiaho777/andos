#include <CoreFoundation/CoreFoundation.h>

int launch_activate_socket(const char *, int **, size_t *);
typedef struct __SecTask *SecTaskRef;
SecTaskRef SecTaskCreateFromSelf(CFAllocatorRef);
CFTypeRef SecTaskCopyValueForEntitlement(SecTaskRef, CFStringRef, CFErrorRef *);

static inline int weatherAuthorization(void)
{
    SecTaskRef task = SecTaskCreateFromSelf(NULL);
    if (!task) return -1;
    CFTypeRef identity = SecTaskCopyValueForEntitlement(task, CFSTR("application-identifier"), NULL);
    CFTypeRef weather = SecTaskCopyValueForEntitlement(task, CFSTR("com.apple.developer.weatherkit"), NULL);
    int missing = 0;
    if (!identity || CFGetTypeID(identity) != CFStringGetTypeID() || !CFStringGetLength((CFStringRef)identity))
        missing |= 1;
    if (!weather || !CFEqual(weather, kCFBooleanTrue)) missing |= 2;
    if (identity) CFRelease(identity);
    if (weather) CFRelease(weather);
    CFRelease(task);
    return missing;
}
