// macOS 14+. A single process owns one selected window and exits when its pipe closes.
#import <Cocoa/Cocoa.h>
#import <ApplicationServices/ApplicationServices.h>
#import <ScreenCaptureKit/ScreenCaptureKit.h>
#import <VideoToolbox/VideoToolbox.h>
#include <unistd.h>
#include <math.h>
#include <string.h>

static SCWindow *window;
static SCContentFilter *filter;
static SCStreamConfiguration *config;
static VTCompressionSessionRef encoder;
static BOOL control, watching, pending, dragging;
static int64_t frame;
static CGPoint lastPoint;
static NSString *requested;
static NSArray<NSString *> *bundleIDs;

static void fail(NSString *reason) {
    NSAlert *alert = [NSAlert new];
    alert.messageText = @"Ultima window sharing";
    alert.informativeText = reason;
    [NSApp activateIgnoringOtherApps:YES];
    [alert runModal];
    exit(1);
}

// Convert VideoToolbox length-prefixed H.264 to the Annex B access units used by Ultima.
static void encoded(void *ctx, void *ref, OSStatus status, VTEncodeInfoFlags flags, CMSampleBufferRef sample) {
    @autoreleasepool {
        if (status || !sample) exit(1);
        CMFormatDescriptionRef fmt = CMSampleBufferGetFormatDescription(sample);
        NSArray *attachments = (__bridge NSArray *)CMSampleBufferGetSampleAttachmentsArray(sample, false);
        BOOL key = ![attachments.firstObject[(__bridge NSString *)kCMSampleAttachmentKey_NotSync] boolValue];
        NSMutableData *packet = [NSMutableData data];
        const uint8_t prefix[] = {0, 0, 0, 1};
        size_t count = 0;
        int lengthSize = 0;
        if (CMVideoFormatDescriptionGetH264ParameterSetAtIndex(fmt, 0, NULL, NULL, &count, &lengthSize) ||
            lengthSize != 4) exit(1);
        if (key) for (size_t i = 0; i < count; ++i) {
            const uint8_t *data;
            size_t length;
            if (CMVideoFormatDescriptionGetH264ParameterSetAtIndex(fmt, i, &data, &length, NULL, NULL)) exit(1);
            [packet appendBytes:prefix length:4];
            [packet appendBytes:data length:length];
        }
        CMBlockBufferRef block = CMSampleBufferGetDataBuffer(sample);
        if (!block) exit(1);
        size_t size = CMBlockBufferGetDataLength(block);
        for (size_t offset = 0; offset < size;) {
            uint32_t n;
            if (size - offset < 4 || CMBlockBufferCopyDataBytes(block, offset, 4, &n)) exit(1);
            n = CFSwapInt32BigToHost(n);
            offset += 4;
            if (!n || n > size - offset || n > 4194304) exit(1);
            [packet appendBytes:prefix length:4];
            size_t pos = packet.length;
            packet.length += n;
            if (CMBlockBufferCopyDataBytes(block, offset, n, (uint8_t *)packet.mutableBytes + pos)) exit(1);
            offset += n;
        }
        if (!packet.length || packet.length > 4194304) exit(1);
        uint32_t length = CFSwapInt32HostToBig((uint32_t)packet.length);
        fwrite(&length, 4, 1, stdout);
        fputc(key ? 1 : 0, stdout);
        fwrite(packet.bytes, 1, packet.length, stdout);
        if (fflush(stdout)) exit(1);
    }
}

// Read fresh bounds. A different front window, even in the same process, may never receive input.
static BOOL bounds(BOOL front, CGRect *result) {
    NSArray *rows = CFBridgingRelease(CGWindowListCopyWindowInfo(
        kCGWindowListOptionOnScreenOnly | kCGWindowListExcludeDesktopElements, kCGNullWindowID));
    for (NSDictionary *row in rows) {
        if ([row[(__bridge NSString *)kCGWindowLayer] intValue] != 0) continue;
        if ([row[(__bridge NSString *)kCGWindowNumber] unsignedIntValue] == window.windowID) {
            return [row[(__bridge NSString *)kCGWindowOwnerPID] intValue] == window.owningApplication.processID &&
                CGRectMakeWithDictionaryRepresentation((__bridge CFDictionaryRef)row[(__bridge NSString *)kCGWindowBounds], result);
        }
        if (front) return NO;
    }
    return NO;
}

static void capture(void) {
    if (pending) return;
    CGRect rect;
    if (!bounds(NO, &rect)) exit(0);
    if (!watching) return;
    if (fabs(rect.size.width - window.frame.size.width) > 1 ||
        fabs(rect.size.height - window.frame.size.height) > 1) exit(0);
    pending = YES;
    [SCScreenshotManager captureSampleBufferWithFilter:filter configuration:config
        completionHandler:^(CMSampleBufferRef sample, NSError *error) {
        if (error || !sample) exit(1);
        CVPixelBufferRef image = CMSampleBufferGetImageBuffer(sample);
        if (!image || VTCompressionSessionEncodeFrame(encoder, image, CMTimeMake(++frame, 8),
                kCMTimeInvalid, NULL, NULL, NULL)) exit(1);
        dispatch_async(dispatch_get_main_queue(), ^{ pending = NO; });
    }];
}

// An app can keep a sheet or dialog focused over its main window. Refuse mismatched AX focus.
static BOOL focused(CGRect rect) {
    if (fabs(rect.size.width - window.frame.size.width) > 1 ||
        fabs(rect.size.height - window.frame.size.height) > 1) return NO;
    AXUIElementRef app = AXUIElementCreateApplication(window.owningApplication.processID);
    if (!app) return NO;
    AXUIElementSetMessagingTimeout(app, 0.15);
    CFTypeRef target = NULL, pos = NULL, size = NULL;
    CGPoint p;
    CGSize s;
    BOOL ok = AXUIElementCopyAttributeValue(app, kAXFocusedWindowAttribute, &target) == kAXErrorSuccess &&
        target && CFGetTypeID(target) == AXUIElementGetTypeID() &&
        AXUIElementCopyAttributeValue((AXUIElementRef)target, kAXPositionAttribute, &pos) == kAXErrorSuccess &&
        AXUIElementCopyAttributeValue((AXUIElementRef)target, kAXSizeAttribute, &size) == kAXErrorSuccess &&
        pos && size && CFGetTypeID(pos) == AXValueGetTypeID() && CFGetTypeID(size) == AXValueGetTypeID() &&
        AXValueGetValue((AXValueRef)pos, kAXValueCGPointType, &p) &&
        AXValueGetValue((AXValueRef)size, kAXValueCGSizeType, &s) &&
        fabs(p.x - rect.origin.x) <= 1 && fabs(p.y - rect.origin.y) <= 1 &&
        fabs(s.width - rect.size.width) <= 1 && fabs(s.height - rect.size.height) <= 1;
    if (pos) CFRelease(pos);
    if (size) CFRelease(size);
    if (target) CFRelease(target);
    CFRelease(app);
    return ok;
}

static void post(CGEventRef event) {
    if (!event) return;
    CGEventSetFlags(event, 0);
    CGEventPostToPid(window.owningApplication.processID, event);
    CFRelease(event);
}

static void input(NSString *line) {
    if ([line isEqual:@"watch"]) { watching = YES; return; }
    if ([line isEqual:@"idle"]) { watching = dragging = NO; return; }
    if (!watching || !control) return;
    CGRect rect;
    if (!AXIsProcessTrusted() || NSWorkspace.sharedWorkspace.frontmostApplication.processIdentifier !=
            window.owningApplication.processID || !bounds(YES, &rect) || !focused(rect)) {
        dragging = NO;
        return;
    }
    NSArray<NSString *> *args = [line componentsSeparatedByString:@" "];
    NSString *op = args.firstObject;
    if ([op isEqual:@"key"] && args.count == 2) {
        int code = args[1].intValue;
        NSDictionary *keys = @{@0xff0d:@36, @0xff08:@51, @0xff1b:@53, @0xff51:@123,
                               @0xff52:@126, @0xff53:@124, @0xff54:@125};
        NSNumber *key = keys[@(code)];
        if (!key && (code < 32 || code > 126)) return;
        for (int down = 1; down >= 0; --down) {
            CGEventRef event = CGEventCreateKeyboardEvent(NULL, key.unsignedShortValue, down);
            UniChar ch = code;
            if (event && !key) CGEventKeyboardSetUnicodeString(event, 1, &ch);
            post(event);
        }
        return;
    }
    if (args.count < 3) return;
    double x = args[1].doubleValue, y = args[2].doubleValue;
    if (!(x >= 0 && x <= 1 && y >= 0 && y <= 1)) return;
    CGPoint p = CGPointMake(rect.origin.x + x * (rect.size.width - 1), rect.origin.y + y * (rect.size.height - 1));
    if ([op isEqual:@"scroll"] && args.count == 5) {
        CGEventRef e = CGEventCreateScrollWheelEvent(NULL, kCGScrollEventUnitPixel, 2,
            (int)(-36 * args[4].doubleValue), (int)(-36 * args[3].doubleValue));
        if (e) CGEventSetLocation(e, p);
        post(e);
    } else if ([op isEqual:@"down"]) {
        dragging = YES;
        post(CGEventCreateMouseEvent(NULL, kCGEventLeftMouseDown, p, kCGMouseButtonLeft));
    } else if (dragging && [op isEqual:@"move"]) {
        post(CGEventCreateMouseEvent(NULL, kCGEventLeftMouseDragged, p, kCGMouseButtonLeft));
    } else if (dragging && ([op isEqual:@"up"] || [op isEqual:@"cancel"])) {
        dragging = NO;
        post(CGEventCreateMouseEvent(NULL, kCGEventLeftMouseUp, [op isEqual:@"cancel"] ? lastPoint : p, kCGMouseButtonLeft));
    }
    lastPoint = p;
}

static void start(void) {
    if (control) {
        NSDictionary *options = @{(__bridge NSString *)kAXTrustedCheckOptionPrompt:@YES};
        if (!AXIsProcessTrustedWithOptions((__bridge CFDictionaryRef)options))
            fail(@"Allow Accessibility in System Settings → Privacy & Security, then retry or choose view only.");
        [[NSRunningApplication runningApplicationWithProcessIdentifier:window.owningApplication.processID]
            activateWithOptions:0];
    }
    CGSize size = window.frame.size;
    double scale = MIN(1., MIN(1600. / size.width, 1000. / size.height));
    int w = (int)(size.width * scale) & ~1, h = (int)(size.height * scale) & ~1;
    filter = [[SCContentFilter alloc] initWithDesktopIndependentWindow:window];
    config = [SCStreamConfiguration new];
    config.width = w;
    config.height = h;
    config.ignoreShadowsSingleWindow = YES;
    config.showsCursor = NO;
    config.pixelFormat = kCVPixelFormatType_32BGRA;
    if (VTCompressionSessionCreate(NULL, w, h, kCMVideoCodecType_H264, NULL, NULL, NULL, encoded, NULL, &encoder) ||
        VTSessionSetProperty(encoder, kVTCompressionPropertyKey_RealTime, kCFBooleanTrue) ||
        VTSessionSetProperty(encoder, kVTCompressionPropertyKey_AllowFrameReordering, kCFBooleanFalse) ||
        VTSessionSetProperty(encoder, kVTCompressionPropertyKey_MaxKeyFrameInterval, (__bridge CFNumberRef)@8) ||
        VTSessionSetProperty(encoder, kVTCompressionPropertyKey_AverageBitRate, (__bridge CFNumberRef)@2000000)) exit(1);
    NSString *label = window.owningApplication.applicationName;
    NSCharacterSet *invalid = [[NSCharacterSet characterSetWithCharactersInString:
        @"abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789 ._-"] invertedSet];
    if (!label.length || label.length > 48 || [label rangeOfCharacterFromSet:invalid].location != NSNotFound)
        label = @"Mac window";
    printf("%s|%d|%d|%d\n", label.UTF8String, w, h, control ? 1 : 0);
    fflush(stdout);
    [NSTimer scheduledTimerWithTimeInterval:0.125 repeats:YES block:^(NSTimer *timer) { capture(); }];
}

static void selectWindow(int retries) {
    [SCShareableContent getShareableContentExcludingDesktopWindows:YES onScreenWindowsOnly:YES
        completionHandler:^(SCShareableContent *content, NSError *error) {
        dispatch_async(dispatch_get_main_queue(), ^{
            if (error) fail(@"Allow Screen Recording for Ultima in Privacy & Security and reopen the app.");
            NSMutableArray<SCWindow *> *choices = [NSMutableArray array];
            for (SCWindow *item in content.windows) {
                if (!item.owningApplication || item.windowLayer != 0 || item.frame.size.width < 100 ||
                    item.frame.size.height < 80 || item.owningApplication.processID == getpid()) continue;
                if (requested && ![bundleIDs containsObject:item.owningApplication.bundleIdentifier]) continue;
                [choices addObject:item];
            }
            if (requested) {
                NSArray *ordered = CFBridgingRelease(CGWindowListCopyWindowInfo(
                    kCGWindowListOptionOnScreenOnly | kCGWindowListExcludeDesktopElements, kCGNullWindowID));
                for (NSDictionary *row in ordered) {
                    for (SCWindow *item in choices) {
                        if (item.windowID == [row[(__bridge NSString *)kCGWindowNumber] unsignedIntValue]) {
                            window = item;
                            start();
                            return;
                        }
                    }
                }
                if (!retries) exit(1);
                dispatch_after(dispatch_time(DISPATCH_TIME_NOW, NSEC_PER_SEC / 2), dispatch_get_main_queue(),
                               ^{ selectWindow(retries - 1); });
                return;
            }
            if (!choices.count) fail(@"Open a visible application window and try again.");
            NSAlert *picker = [NSAlert new];
            picker.messageText = @"Share one Mac window";
            picker.informativeText = @"All confirmed devices can see this window, including changes of tabs or chats. Control permits clicks and typing while this window is frontmost.";
            NSPopUpButton *menu = [[NSPopUpButton alloc] initWithFrame:NSMakeRect(0,0,440,28) pullsDown:NO];
            for (SCWindow *item in choices)
                [menu addItemWithTitle:[NSString stringWithFormat:@"%ld. %@ — %@", (long)menu.numberOfItems+1,
                    item.owningApplication.applicationName, item.title ?: @""]];
            picker.accessoryView = menu;
            [picker addButtonWithTitle:@"View only"];
            [picker addButtonWithTitle:@"Allow control"];
            [picker addButtonWithTitle:@"Cancel"];
            [NSApp activateIgnoringOtherApps:YES];
            NSModalResponse response = [picker runModal];
            if (response != NSAlertFirstButtonReturn && response != NSAlertSecondButtonReturn) exit(0);
            control = response == NSAlertSecondButtonReturn;
            window = choices[menu.indexOfSelectedItem];
            start();
        });
    }];
}

int main(int argc, const char **argv) {
    @autoreleasepool {
        [NSApplication sharedApplication];
        [NSApp setActivationPolicy:NSApplicationActivationPolicyAccessory];
        if (!CGPreflightScreenCaptureAccess() && !CGRequestScreenCaptureAccess())
            fail(@"Enable Screen Recording in System Settings → Privacy & Security and reopen Ultima.");
        if (argc == 3) {
            requested = [NSString stringWithUTF8String:argv[1]];
            bundleIDs = (@{@"telegram":@[@"ru.keepcoder.Telegram", @"org.telegram.desktop"],
                           @"chrome":@[@"com.google.Chrome"], @"chromium":@[@"org.chromium.Chromium"],
                           @"studio":@[@"com.google.android.studio"]})[requested];
            if (!bundleIDs) return 1;
            control = !strcmp(argv[2], "control");
            NSURL *url = nil;
            for (NSString *identifier in bundleIDs) {
                url = [NSWorkspace.sharedWorkspace URLForApplicationWithBundleIdentifier:identifier];
                if (url) break;
            }
            if (!url) return 1;
            [NSWorkspace.sharedWorkspace openApplicationAtURL:url configuration:[NSWorkspaceOpenConfiguration configuration]
                completionHandler:^(NSRunningApplication *app, NSError *error) {
                    if (error) exit(1);
                    dispatch_async(dispatch_get_main_queue(), ^{ selectWindow(32); });
                }];
        } else if (argc == 1) selectWindow(0);
        else return 1;
        dispatch_async(dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^{
            char line[256];
            while (fgets(line, sizeof(line), stdin)) @autoreleasepool {
                line[strcspn(line, "\n")] = 0;
                NSString *command = [NSString stringWithUTF8String:line];
                dispatch_async(dispatch_get_main_queue(), ^{ input(command); });
            }
            exit(0);
        });
        [NSApp run];
    }
    return 0;
}
