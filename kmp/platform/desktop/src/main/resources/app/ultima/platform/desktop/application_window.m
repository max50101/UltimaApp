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
static BOOL control, watching, pending, dragging, forceKey;
static NSTimer *captureTimer;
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
    NSDictionary *options = forceKey ? @{(__bridge NSString *)kVTEncodeFrameOptionKey_ForceKeyFrame: @YES} : nil;
    forceKey = NO;
    CMTime timestamp = CMClockGetTime(CMClockGetHostTimeClock());
    [SCScreenshotManager captureSampleBufferWithFilter:filter configuration:config
        completionHandler:^(CMSampleBufferRef sample, NSError *error) {
        if (error || !sample) exit(1);
        CVPixelBufferRef image = CMSampleBufferGetImageBuffer(sample);
        if (!image || VTCompressionSessionEncodeFrame(encoder, image, timestamp,
                kCMTimeInvalid, (__bridge CFDictionaryRef)options, NULL, NULL)) exit(1);
        dispatch_async(dispatch_get_main_queue(), ^{ pending = NO; });
    }];
}

static void quality(int fps, int bitrate) {
    if (VTSessionSetProperty(encoder, kVTCompressionPropertyKey_AverageBitRate,
                             (__bridge CFNumberRef)@(bitrate))) return;
    [captureTimer invalidate];
    captureTimer = [NSTimer scheduledTimerWithTimeInterval:1.0 / fps repeats:YES block:^(NSTimer *timer) { capture(); }];
    forceKey = YES;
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
    if ([line isEqual:@"watch"]) { watching = YES; quality(8, 2000000); return; }
    if ([line isEqual:@"idle"]) { watching = dragging = NO; return; }
    if (watching && [line isEqual:@"keyframe"]) { forceKey = YES; return; }
    if (watching && [line isEqual:@"quality low"]) { quality(6, 1100000); return; }
    if (watching && [line isEqual:@"quality normal"]) { quality(8, 2000000); return; }
    if (watching && [line isEqual:@"quality high"]) { quality(12, 3200000); return; }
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
        UniChar characters[2];
        size_t length = 1;
        if (!key) {
            if (code >= 0x010000a0 && code <= 0x0110ffff) code &= 0xffffff;
            else if (code < 32 || code > 126) return;
            if ((code >= 0xd800 && code <= 0xdfff) || code == 0x2028 || code == 0x2029) return;
            if (code <= 0xffff) characters[0] = (UniChar)code;
            else {
                CFStringGetSurrogatePairForLongCharacter(code, characters);
                length = 2;
            }
        }
        for (int down = 1; down >= 0; --down) {
            CGEventRef event = CGEventCreateKeyboardEvent(NULL, key.unsignedShortValue, down);
            if (event && !key) CGEventKeyboardSetUnicodeString(event, length, characters);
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
    } else if ([op isEqual:@"right"] && !dragging) {
        post(CGEventCreateMouseEvent(NULL, kCGEventRightMouseDown, p, kCGMouseButtonRight));
        post(CGEventCreateMouseEvent(NULL, kCGEventRightMouseUp, p, kCGMouseButtonRight));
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
    captureTimer = [NSTimer scheduledTimerWithTimeInterval:0.125 repeats:YES block:^(NSTimer *timer) { capture(); }];
}

// Keep the native window reference with the row through filtering and selection.
@interface WindowList : NSObject <NSTableViewDataSource, NSTableViewDelegate, NSSearchFieldDelegate>
@property(nonatomic, strong) NSArray *items;
@property(nonatomic, strong) NSArray *rows;
@property(nonatomic, strong) NSTableView *table;
@property(nonatomic, strong) NSButton *accept;
@property(nonatomic, strong) NSButton *allow;
@property(nonatomic, strong) NSRunningApplication *toReveal;
@end

@implementation WindowList
- (NSString *)label:(id)item {
    if ([item isKindOfClass:NSString.class]) return item;
    if ([item isKindOfClass:NSRunningApplication.class])
        return [NSString stringWithFormat:@"Show %@…", [item localizedName]];
    SCWindow *candidate = item;
    return [NSString stringWithFormat:@"%@   —   %@", candidate.owningApplication.applicationName,
            candidate.title.length ? candidate.title : @"Untitled window"];
}
- (NSInteger)numberOfRowsInTableView:(NSTableView *)tableView { return self.rows.count; }
- (BOOL)tableView:(NSTableView *)tableView isGroupRow:(NSInteger)row {
    return [self.rows[row] isKindOfClass:NSString.class];
}
- (BOOL)tableView:(NSTableView *)tableView shouldSelectRow:(NSInteger)row {
    return ![self.rows[row] isKindOfClass:NSString.class];
}
- (void)finish:(NSButton *)sender {
    [NSApp stopModalWithCode:sender.tag];
}
- (void)showApp:(NSButton *)sender {
    NSInteger row = [self.table rowForView:sender];
    if (row < 0 || row >= (NSInteger)self.rows.count) return;
    id item = self.rows[row];
    if (![item isKindOfClass:NSRunningApplication.class]) return;
    self.toReveal = item;
    [NSApp stopModalWithCode:NSModalResponseOK];
}
- (CGFloat)tableView:(NSTableView *)tableView heightOfRow:(NSInteger)row {
    return [self.rows[row] isKindOfClass:NSString.class] ? 26 : 54;
}
- (NSView *)tableView:(NSTableView *)tableView viewForTableColumn:(NSTableColumn *)column row:(NSInteger)row {
    id item = self.rows[row];
    if ([item isKindOfClass:NSString.class]) {
        NSTextField *section = [NSTextField labelWithString:item];
        section.textColor = NSColor.secondaryLabelColor;
        section.font = [NSFont systemFontOfSize:12 weight:NSFontWeightSemibold];
        return section;
    }
    SCWindow *candidate = [item isKindOfClass:SCWindow.class] ? item : nil;
    NSRunningApplication *app = candidate ?
        [NSRunningApplication runningApplicationWithProcessIdentifier:candidate.owningApplication.processID] : item;
    NSTableCellView *cell = [[NSTableCellView alloc] initWithFrame:NSMakeRect(0,0,column.width,54)];
    NSImageView *icon = [[NSImageView alloc] initWithFrame:NSMakeRect(10,11,32,32)];
    icon.image = app.icon;
    [cell addSubview:icon];
    cell.imageView = icon;
    NSString *name = candidate.owningApplication.applicationName ?: app.localizedName ?: @"Application";
    NSTextField *title = [NSTextField labelWithString:name];
    title.frame = NSMakeRect(54,27,column.width-144,20);
    title.font = [NSFont systemFontOfSize:14 weight:NSFontWeightSemibold];
    title.lineBreakMode = NSLineBreakByTruncatingTail;
    [cell addSubview:title];
    cell.textField = title;
    NSString *detail = candidate ? (candidate.title.length ? candidate.title : @"Untitled window") :
        @"No visible window on this desktop";
    NSTextField *subtitle = [NSTextField labelWithString:detail];
    subtitle.frame = NSMakeRect(54,7,column.width-144,18);
    subtitle.font = [NSFont systemFontOfSize:12];
    subtitle.textColor = NSColor.secondaryLabelColor;
    subtitle.lineBreakMode = NSLineBreakByTruncatingTail;
    [cell addSubview:subtitle];
    if (!candidate) {
        NSButton *show = [NSButton buttonWithTitle:@"Show" target:self action:@selector(showApp:)];
        show.frame = NSMakeRect(column.width-76,12,70,30);
        show.autoresizingMask = NSViewMinXMargin;
        [cell addSubview:show];
    }
    return cell;
}
- (id)selection {
    NSInteger row = self.table.selectedRow;
    return row >= 0 && row < (NSInteger)self.rows.count ? self.rows[row] : nil;
}
- (void)tableViewSelectionDidChange:(NSNotification *)note {
    id item = [self selection];
    BOOL share = [item isKindOfClass:SCWindow.class];
    self.accept.enabled = share || [item isKindOfClass:NSRunningApplication.class];
    self.accept.title = [item isKindOfClass:NSRunningApplication.class] ? @"Show app" : @"Share window";
    self.allow.enabled = share;
    self.allow.state = NSControlStateValueOff;
}
- (void)filter:(NSString *)query {
    [self.table deselectAll:nil];
    NSMutableArray *result = [NSMutableArray array];
    for (Class kind in @[SCWindow.class, NSRunningApplication.class]) {
        BOOL first = YES;
        for (id item in self.items) {
            if (![item isKindOfClass:kind] || (query.length && ![[self label:item] localizedCaseInsensitiveContainsString:query])) continue;
            if (first) [result addObject:kind == SCWindow.class ? @"Visible windows" : @"Running in the background"];
            [result addObject:item];
            first = NO;
        }
    }
    self.rows = result.count ? result : @[@"No matching windows. Restore the app and refresh."];
    [self.table reloadData];
    [self tableViewSelectionDidChange:nil];
}
- (void)controlTextDidChange:(NSNotification *)note { [self filter:[note.object stringValue]]; }
@end

static void selectWindow(int retries);

static void refreshLater(void) {
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, NSEC_PER_SEC), dispatch_get_main_queue(),
                   ^{ selectWindow(0); });
}

// Bringing an app forward never consents to sharing an arbitrary window of that app.
static void reveal(NSRunningApplication *app) {
    if (!app || app.terminated) { refreshLater(); return; }
    [app unhide];
    [app activateWithOptions:0];
    if (app.bundleURL) {
        [NSWorkspace.sharedWorkspace openApplicationAtURL:app.bundleURL
            configuration:[NSWorkspaceOpenConfiguration configuration]
            completionHandler:^(NSRunningApplication *opened, NSError *error) { refreshLater(); }];
    } else refreshLater();
}

static void selectWindow(int retries) {
    [SCShareableContent getShareableContentExcludingDesktopWindows:YES onScreenWindowsOnly:NO
        completionHandler:^(SCShareableContent *content, NSError *error) {
        dispatch_async(dispatch_get_main_queue(), ^{
            if (error) {
                if ([error.domain isEqualToString:SCStreamErrorDomain] && error.code == SCStreamErrorUserDeclined) {
                    fail(@"macOS denied screen recording. In Privacy & Security → Screen & System Audio Recording, check the app named by macOS. Quit and reopen that app after granting access.");
                }
                fail([NSString stringWithFormat:@"Could not list windows. %@ (%@, %ld)",
                      error.localizedDescription, error.domain, (long)error.code]);
            }
            NSMutableDictionary<NSNumber *, SCWindow *> *candidates = [NSMutableDictionary dictionary];
            NSMutableArray<SCWindow *> *choices = [NSMutableArray array];
            for (SCWindow *item in content.windows) {
                if (!item.owningApplication || item.windowLayer != 0 || item.frame.size.width < 100 ||
                    item.frame.size.height < 80 || item.owningApplication.processID == getpid()) continue;
                if (requested && ![bundleIDs containsObject:item.owningApplication.bundleIdentifier]) continue;
                candidates[@(item.windowID)] = item;
            }
            // Use the same visibility and ownership checks as capture, in front-to-back order.
            NSArray *ordered = CFBridgingRelease(CGWindowListCopyWindowInfo(
                kCGWindowListOptionOnScreenOnly | kCGWindowListExcludeDesktopElements, kCGNullWindowID));
            for (NSDictionary *row in ordered) {
                NSNumber *number = row[(__bridge NSString *)kCGWindowNumber];
                SCWindow *item = candidates[number];
                if (!item || item.owningApplication.processID != [row[(__bridge NSString *)kCGWindowOwnerPID] intValue]) continue;
                [choices addObject:item];
                [candidates removeObjectForKey:number];
            }
            if (requested) {
                if (choices.count) {
                    window = choices.firstObject;
                    start();
                    return;
                }
                if (!retries) exit(1);
                dispatch_after(dispatch_time(DISPATCH_TIME_NOW, NSEC_PER_SEC / 2), dispatch_get_main_queue(),
                               ^{ selectWindow(retries - 1); });
                return;
            }

            // Other Spaces, minimized windows and menu-bar apps may be absent from the on-screen list.
            NSMutableArray<NSRunningApplication *> *hidden = [NSMutableArray array];
            for (NSRunningApplication *app in NSWorkspace.sharedWorkspace.runningApplications) {
                if (!app.localizedName.length || app.processIdentifier == getppid() ||
                    app.processIdentifier == getpid()) continue;
                BOOL offscreen = NO;
                for (SCWindow *item in candidates.allValues)
                    if (item.owningApplication.processID == app.processIdentifier) { offscreen = YES; break; }
                if (!offscreen && app.activationPolicy != NSApplicationActivationPolicyRegular) continue;
                BOOL visible = NO;
                for (SCWindow *item in choices)
                    if (item.owningApplication.processID == app.processIdentifier) { visible = YES; break; }
                if (!visible) [hidden addObject:app];
            }
            NSPanel *picker = [[NSPanel alloc] initWithContentRect:NSMakeRect(0,0,580,510)
                styleMask:NSWindowStyleMaskTitled backing:NSBackingStoreBuffered defer:NO];
            picker.title = @"Share a Mac window";
            picker.titleVisibility = NSWindowTitleHidden;
            picker.titlebarAppearsTransparent = YES;
            picker.releasedWhenClosed = NO;
            NSView *box = picker.contentView;
            NSTextField *heading = [NSTextField labelWithString:picker.title];
            heading.font = [NSFont boldSystemFontOfSize:21];
            heading.frame = NSMakeRect(24,464,400,32);
            [box addSubview:heading];
            WindowList *list = [WindowList new];
            list.items = [choices arrayByAddingObjectsFromArray:hidden];
            NSButton *refresh = [NSButton buttonWithTitle:@"Refresh" target:list action:@selector(finish:)];
            const NSModalResponse refreshResponse = 2;
            refresh.tag = refreshResponse;
            refresh.frame = NSMakeRect(460,464,96,32);
            [box addSubview:refresh];
            NSSearchField *search = [[NSSearchField alloc] initWithFrame:NSMakeRect(24,421,532,32)];
            search.placeholderString = @"Search apps and windows";
            search.delegate = list;
            [box addSubview:search];
            NSScrollView *scroll = [[NSScrollView alloc] initWithFrame:NSMakeRect(24,126,532,284)];
            scroll.hasVerticalScroller = YES;
            list.table = [[NSTableView alloc] initWithFrame:scroll.bounds];
            NSTableColumn *column = [[NSTableColumn alloc] initWithIdentifier:@"Window"];
            column.width = 500;
            [list.table addTableColumn:column];
            list.table.headerView = nil;
            list.table.style = NSTableViewStyleInset;
            list.table.columnAutoresizingStyle = NSTableViewLastColumnOnlyAutoresizingStyle;
            list.table.delegate = list;
            list.table.dataSource = list;
            scroll.documentView = list.table;
            [box addSubview:scroll];
            NSButton *allow = [NSButton checkboxWithTitle:@"Allow clicks and typing while frontmost" target:nil action:nil];
            allow.frame = NSMakeRect(24,88,532,26);
            [box addSubview:allow];
            list.allow = allow;
            NSTextField *notice = [NSTextField labelWithString:
                @"All confirmed devices can see this window, including changes of tab."];
            notice.textColor = NSColor.secondaryLabelColor;
            notice.frame = NSMakeRect(26,65,530,21);
            [box addSubview:notice];
            NSButton *cancel = [NSButton buttonWithTitle:@"Cancel" target:list action:@selector(finish:)];
            cancel.tag = NSModalResponseCancel;
            cancel.keyEquivalent = @"\033";
            cancel.frame = NSMakeRect(315,16,92,34);
            [box addSubview:cancel];
            list.accept = [NSButton buttonWithTitle:@"Share window" target:list action:@selector(finish:)];
            list.accept.tag = NSModalResponseOK;
            list.accept.keyEquivalent = @"\r";
            list.accept.frame = NSMakeRect(412,16,144,34);
            [box addSubview:list.accept];
            [list filter:@""];
            picker.initialFirstResponder = search;
            [picker center];
            [NSApp activateIgnoringOtherApps:YES];
            NSModalResponse response = [NSApp runModalForWindow:picker];
            [picker orderOut:nil];
            if (response == refreshResponse) { selectWindow(0); return; }
            if (response != NSModalResponseOK) exit(0);
            id selected = list.toReveal ?: [list selection];
            if ([selected isKindOfClass:NSRunningApplication.class]) {
                reveal(selected);
                return;
            }
            if (![selected isKindOfClass:SCWindow.class]) exit(0);
            control = allow.state == NSControlStateValueOn;
            window = selected;
            CGRect rect;
            if (!bounds(NO, &rect)) { selectWindow(0); return; }
            start();
        });
    }];
}

int main(int argc, const char **argv) {
    @autoreleasepool {
        [NSApplication sharedApplication];
        [NSApp setActivationPolicy:NSApplicationActivationPolicyAccessory];
        // The interactive picker asks ScreenCaptureKit for the list directly. For a terminal
        // launch, verify access before opening another app on the user's desktop.
        if (argc == 3) {
            if (!CGPreflightScreenCaptureAccess() && !CGRequestScreenCaptureAccess())
                fail(@"Screen recording was denied. Check the app named by macOS in Privacy & Security.");
            requested = [NSString stringWithUTF8String:argv[1]];
            bundleIDs = (@{@"telegram":@[@"ru.keepcoder.Telegram", @"org.telegram.desktop"],
                           @"chrome":@[@"com.google.Chrome"], @"chromium":@[@"org.chromium.Chromium"],
                           @"studio":@[@"com.google.android.studio"]})[requested];
            if (!bundleIDs) return 1;
            control = !strcmp(argv[2], "control");
            NSURL *url = nil;
            // Prefer a running installation when both Telegram variants are installed.
            for (NSRunningApplication *app in NSWorkspace.sharedWorkspace.runningApplications) {
                if ([bundleIDs containsObject:app.bundleIdentifier] && app.bundleURL) {
                    url = app.bundleURL;
                    [app unhide];
                    break;
                }
            }
            for (NSString *identifier in bundleIDs) {
                if (url) break;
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
