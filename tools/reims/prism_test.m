#import "../../userland/src/apk_install.h"
#include <notify.h>

static BOOL launchPrism(void)
{
    if (mkdir(INBOX, 0700)) return NO;
    NSString *source = @"/redwood/bin/Prism.ipa";
    if (![NSFileManager.defaultManager copyItemAtPath:source toPath:@ARCHIVE error:NULL]) return NO;
    NSString *identifier = @"org.hakios.prism";
    int32_t code = 0;
    enum Result result = apply(identifier, nil, NO, 1024 * 1024, &code);
    unlink(ARCHIVE);
    rmdir(INBOX);
    if (result != Installed) {
        fprintf(stderr, "reims: prism installation result=%d code=%d\n", result, code);
        return NO;
    }
    fprintf(stderr, "reims: prism installed org.hakios.prism\n");
    LSApplicationProxy *app = [NSClassFromString(@"LSApplicationProxy") applicationProxyForIdentifier:identifier];
    NSString *container = app.bundleURL.path.stringByDeletingLastPathComponent.lastPathComponent;
    if (!container.length) return NO;
    sleep(4);
    if (apply(identifier, container, YES, 0, &code) != OpenRequested) return NO;
    fprintf(stderr, "reims: prism open requested\n");
    return YES;
}

int main(void)
{
    @autoreleasepool {
        sleep(2);
        int token, changed = 0;
        if (notify_register_check("org.hakios.prism.ended", &token) != NOTIFY_STATUS_OK) return 1;
        BOOL ok = notify_check(token, &changed) == NOTIFY_STATUS_OK && launchPrism();
        changed = 0;
        for (unsigned i = 0; ok && !changed && i < 300; ++i) {
            usleep(100000);
            ok = notify_check(token, &changed) == NOTIFY_STATUS_OK;
        }
        notify_cancel(token);
        fprintf(stderr, "reims: prism %s\n", ok && changed ? "playback ended" : "failed");
        return ok && changed ? 0 : 1;
    }
}
