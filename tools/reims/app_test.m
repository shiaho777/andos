#import "../../userland/src/apk_install.h"
#include <notify.h>

static BOOL launchApp(NSString *name)
{
    if (mkdir(INBOX, 0700)) return NO;
    NSString *source = [NSString stringWithFormat:@"/redwood/bin/%@.ipa", name];
    NSString *tag = name.lowercaseString;
    NSString *identifier = [@"org.hakios." stringByAppendingString:tag];
    int32_t code = 0;
    BOOL copied = [NSFileManager.defaultManager copyItemAtPath:source toPath:@ARCHIVE error:NULL];
    enum Result result = copied ? apply(identifier, nil, NO, 1024 * 1024, &code) : Unavailable;
    unlink(ARCHIVE);
    rmdir(INBOX);
    if (result != Installed) {
        fprintf(stderr, "reims: %s installation result=%d code=%d\n", tag.UTF8String, result, code);
        return NO;
    }
    fprintf(stderr, "reims: %s installed %s\n", tag.UTF8String, identifier.UTF8String);
    LSApplicationProxy *app = [NSClassFromString(@"LSApplicationProxy") applicationProxyForIdentifier:identifier];
    NSString *container = app.bundleURL.path.stringByDeletingLastPathComponent.lastPathComponent;
    if (!container.length) return NO;
    sleep(4);
    if (apply(identifier, container, YES, 0, &code) != OpenRequested) return NO;
    fprintf(stderr, "reims: %s open requested\n", tag.UTF8String);
    return YES;
}

int main(int argc, char **argv)
{
    @autoreleasepool {
        if (argc != 2) return 1;
        NSString *name = @(argv[1]);
        BOOL luma = [name isEqualToString:@"Luma"];
        if (!luma && ![name isEqualToString:@"Prism"]) return 1;
        sleep(2);
        int token, changed = 0;
        const char *event = luma ? "org.hakios.luma.ended" : "org.hakios.prism.ended";
        BOOL ok = notify_register_check(event, &token) == NOTIFY_STATUS_OK;
        if (ok) {
            ok = notify_check(token, &changed) == NOTIFY_STATUS_OK && launchApp(name);
            changed = 0;
            for (unsigned i = 0; ok && !changed && i < 300; ++i) {
                usleep(100000);
                ok = notify_check(token, &changed) == NOTIFY_STATUS_OK;
            }
            if (luma && ok && changed) {
                uint64_t code = 0;
                if (notify_get_state(token, &code) || code) {
                    fprintf(stderr, "reims: luma error=%llu\n", code);
                    ok = NO;
                }
            }
            notify_cancel(token);
        }
        if (ok && changed && luma) sleep(1);
        fprintf(stderr, "reims: %s %s\n", name.lowercaseString.UTF8String,
                ok && changed ? (luma ? "rendered" : "playback ended") : "failed");
        return ok && changed ? 0 : 1;
    }
}
