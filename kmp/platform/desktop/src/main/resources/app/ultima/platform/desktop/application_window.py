"""Local X11 picker and single-window H.264 source. No desktop or region capture fallback."""
import ctypes as c
import os
import struct
import subprocess
import sys
import time

import gi
gi.require_version("Gtk", "3.0")
gi.require_version("Wnck", "3.0")
gi.require_version("Gst", "1.0")
gi.require_version("Gdk", "3.0")
gi.require_version("GdkX11", "3.0")
from gi.repository import Gdk, GdkX11, GLib, Gst, Gtk, Wnck

LAUNCH = {
    "telegram": ("Telegram", os.path.expanduser("~/.local/bin/Telegram/Telegram")),
    "chrome": ("Chrome", "/usr/bin/google-chrome"),
    "chromium": ("Chromium", "/usr/bin/chromium"),
    "studio": ("Android Studio", "/opt/android-studio/bin/studio"),
}


def timestamp():
    return GdkX11.x11_get_server_time(Gdk.get_default_root_window())


APPS = {"telegramdesktop": "Telegram", "org.telegram.desktop": "Telegram",
        "telegram": "Telegram", "google-chrome": "Chrome", "chromium": "Chromium",
        "jetbrains-studio": "Android Studio", "android-studio": "Android Studio"}
X = c.CDLL("libX11.so.6")
composite = c.CDLL("libXcomposite.so.1")
ptr, xid, integer, uint = c.c_void_p, c.c_ulong, c.c_int, c.c_uint


class Image(c.Structure):
    _fields_ = [(name, integer) for name in ("width", "height", "offset", "format")] + [
        ("data", ptr)] + [(name, integer) for name in
                          ("order", "unit", "bit_order", "pad", "depth", "stride", "bits")]


class Event(c.Structure):
    # XKeyEvent and XButtonEvent share this layout. Reserve the full XEvent union.
    _fields_ = [("type", integer), ("serial", xid), ("send", integer), ("display", ptr),
                ("window", xid), ("root", xid), ("sub", xid), ("time", xid),
                ("x", integer), ("y", integer), ("rx", integer), ("ry", integer),
                ("state", uint), ("detail", uint), ("same", integer), ("padding", xid * 24)]


def bind(fn, result, *args):
    fn.restype, fn.argtypes = result, args
    return fn


open_display = bind(X.XOpenDisplay, ptr, c.c_char_p)
root = bind(X.XDefaultRootWindow, xid, ptr)
redirect = bind(composite.XCompositeRedirectWindow, None, ptr, xid, integer)
name_pixmap = bind(composite.XCompositeNameWindowPixmap, xid, ptr, xid)
free_pixmap = bind(X.XFreePixmap, integer, ptr, xid)
geometry = bind(X.XGetGeometry, integer, ptr, xid, *([ptr] * 7))
get_image = bind(X.XGetImage, c.POINTER(Image), ptr, xid, integer, integer, uint, uint, xid, integer)
destroy_image = bind(X.XDestroyImage, integer, ptr)
select_input = bind(X.XSelectInput, integer, ptr, xid, xid)
pending = bind(X.XPending, integer, ptr)
next_event = bind(X.XNextEvent, integer, ptr, ptr)
send_event = bind(X.XSendEvent, integer, ptr, xid, integer, xid, ptr)
keycode = bind(X.XKeysymToKeycode, c.c_ubyte, ptr, xid)
keysym = bind(X.XkbKeycodeToKeysym, xid, ptr, c.c_ubyte, integer, integer)
translate = bind(X.XTranslateCoordinates, integer, ptr, xid, xid, integer, integer, ptr, ptr, ptr)
flush = bind(X.XFlush, integer, ptr)


# Maximum width and height, frames per second, target kbit/s.
PROFILES = {"low": (1280, 800, 9, 1300), "normal": (1600, 1000, 12, 2600),
            "high": (1920, 1200, 18, 4200)}


class Window:
    def __init__(self, target, control):
        self.display = open_display(None)
        if not self.display or not target or target == root(self.display):
            raise RuntimeError("No application window")
        Wnck.Screen.get_default().force_update()
        self.window = Wnck.Window.get(target)
        if not self.window or self.window.is_minimized():
            raise RuntimeError("Not a visible client")
        self.target, self.control = target, control
        self.pipeline = None
        self.hardware = Gst.ElementFactory.find("nvcudah264enc") is not None
        self.profile = PROFILES["normal"]
        self.streaming = False
        self.ended = False
        self.window.connect("state-changed", self.state_changed)
        self.down = False
        self.count = 0
        self.failures = 0
        # DestroyNotify and UnmapNotify end consent, even if an XID is later reused.
        select_input(self.display, target, 1 << 17)
        # A reparenting WM may redirect the outer frame only. Request automatic
        # compositing on the selected client before naming its backing pixmap.
        redirect(self.display, target, 0)
        self.pixmap = name_pixmap(self.display, target)
        self.size = self.dimensions(self.pixmap)

    def dimensions(self, drawable):
        values = (xid * 7)()
        if not geometry(self.display, drawable, *(c.byref(values, i * c.sizeof(xid)) for i in range(7))):
            raise RuntimeError("Window closed")
        w, h = values[3], values[4]
        if not (32 <= w <= 8192 and 32 <= h <= 8192 and w * h <= 16777216):
            raise RuntimeError("Unsupported window dimensions")
        return w, h

    def state_changed(self, window, changed, state):
        if state & Wnck.WindowState.MINIMIZED:
            self.ended = True

    def valid(self):
        if self.ended or self.window.is_minimized() or Wnck.Window.get(self.target) != self.window:
            return False
        event = Event()
        while pending(self.display):
            next_event(self.display, c.byref(event))
            if event.type in (17, 18):
                return False
        return True

    def reset(self):
        self.previous = None
        if self.pipeline:
            self.pipeline.set_state(Gst.State.NULL)
            self.pipeline = None

    def compress(self, data):
        w, h = self.size
        width, height, fps, bitrate = self.profile
        if not self.pipeline:
            scale = min(1, width / w, height / h)
            ow, oh = (max(2, int(n * scale) // 2 * 2) for n in self.size)
            codec = (
                f"nvcudah264enc name=encoder preset=p4 tune=ultra-low-latency rate-control=cbr bitrate={bitrate} "
                f"gop-size={fps} b-frames=0 zero-reorder-delay=true repeat-sequence-header=true"
                if self.hardware else
                f"x264enc name=encoder tune=zerolatency speed-preset=ultrafast bitrate={bitrate} "
                f"key-int-max={fps} byte-stream=true threads=2"
            )
            self.pipeline = Gst.parse_launch(
                f"appsrc name=src format=time is-live=true caps=video/x-raw,format=BGRx,width={w},height={h},framerate={fps}/1 "
                f"! videoscale ! video/x-raw,width={ow},height={oh},pixel-aspect-ratio=1/1 "
                f"! videoconvert ! video/x-raw,format={'NV12' if self.hardware else 'I420'} "
                f"! {codec} "
                "! video/x-h264,profile=baseline,stream-format=byte-stream,alignment=au ! appsink name=sink sync=false")
            if self.pipeline.set_state(Gst.State.PLAYING) == Gst.StateChangeReturn.FAILURE:
                raise RuntimeError("Encoder unavailable")
            self.count = 0
        buf = Gst.Buffer.new_wrapped(data)
        buf.pts, buf.duration = self.count * Gst.SECOND // fps, Gst.SECOND // fps
        self.count += 1
        if self.pipeline.get_by_name("src").emit("push-buffer", buf) != Gst.FlowReturn.OK:
            raise RuntimeError("Encoder stopped")
        sample = self.pipeline.get_by_name("sink").emit("try-pull-sample", Gst.SECOND)
        if not sample:
            raise RuntimeError("Encoder stalled")
        out = sample.get_buffer()
        return not out.has_flags(Gst.BufferFlags.DELTA_UNIT), out.extract_dup(0, out.get_size())

    def encode(self):
        if self.dimensions(self.target) != self.size:
            self.reset()
            free_pixmap(self.display, self.pixmap)
            self.pixmap = name_pixmap(self.display, self.target)
            self.size = self.dimensions(self.pixmap)
        w, h = self.size
        # Read only the compositor's backing pixmap, never the rectangle on the root window.
        image = get_image(self.display, self.pixmap, 0, 0, w, h, -1, 2)
        if not image:
            raise RuntimeError("Window unavailable")
        try:
            info = image.contents
            if (info.bits, info.order, info.stride) != (32, 0, w * 4):
                raise RuntimeError("Unsupported X11 format")
            data = c.string_at(info.data, info.stride * h)
        finally:
            destroy_image(image)
        # Compare before encoding. A still window gets a refresh once a second, while
        # the very next changed pixel or explicit key frame goes through immediately.
        now = time.monotonic()
        if self.previous == data and now - self.sent_at < 1:
            return None
        try:
            packet = self.compress(data)
        except (GLib.Error, RuntimeError):
            if not self.hardware:
                raise
            # A registered plugin need not have an available NVENC session.
            self.reset()
            self.hardware = False
            packet = self.compress(data)
        self.previous, self.sent_at = data, now
        return packet

    def send(self, kind, detail, state=0, x=0, y=0):
        # Never move the real pointer or type into whichever app happens to have focus.
        # Qt uses the root coordinates for hit testing, even for client-directed events.
        rx, ry, child = integer(), integer(), xid()
        if not translate(self.display, self.target, root(self.display), x, y,
                         c.byref(rx), c.byref(ry), c.byref(child)):
            return
        event = Event(type=kind, display=self.display, window=self.target, root=root(self.display),
                      rx=rx.value, ry=ry.value, time=int(time.monotonic() * 1000) & 0xffffffff,
                      detail=detail, state=state, same=1, x=x, y=y)
        send_event(self.display, self.target, 0, 0, c.byref(event))

    def command(self, line):
        if line in ("watch", "idle"):
            self.streaming = line == "watch"
            self.profile = PROFILES["normal"]
            if self.streaming and self.control and self.valid():
                self.window.activate(timestamp())
            self.reset()
            self.down = False
            return
        # These only affect encoding. A view-only stream also needs loss recovery.
        if self.streaming and line == "keyframe":
            self.previous = None
            if self.pipeline:
                request = Gst.Structure.new_empty("GstForceKeyUnit")
                request.set_value("all-headers", True)
                event = Gst.Event.new_custom(Gst.EventType.CUSTOM_UPSTREAM, request)
                if not self.pipeline.get_by_name("encoder").get_static_pad("src").send_event(event):
                    self.reset()
            return
        if self.streaming and line.startswith("quality ") and line[8:] in PROFILES:
            self.profile = PROFILES[line[8:]]
            self.reset()  # new SPS/PPS and key frame at the new size
            return
        if not self.streaming or not self.control or not self.valid():
            return
        kind, *args = line.split()
        if kind == "key":
            symbol = int(args[0])
            # Russian is often in a second XKB group. Carry the group on
            # this window's events only, without switching the user's layout.
            if 0x010000a0 <= symbol <= 0x0110ffff:
                symbol = Gdk.unicode_to_keyval(symbol & 0xffffff)
            code = keycode(self.display, symbol)
            if not code:
                return
            for group in range(4):
                for level in (0, 1):
                    if keysym(self.display, code, group, level) == symbol:
                        state = (group << 13) | level
                        self.send(2, code, state)
                        self.send(3, code, state)
                        flush(self.display)
                        return
        else:
            x, y = [min(n - 1, max(0, int(float(v) * n))) for v, n in zip(args, self.size)]
            if kind == "scroll":
                for delta, negative, positive in ((float(args[2]), 6, 7), (float(args[3]), 4, 5)):
                    button = negative if delta < 0 else positive
                    for _ in range(min(10, max(1, round(abs(delta))) if delta else 0)):
                        self.send(4, button, 0, x, y)
                        self.send(5, button, 0, x, y)
            elif kind == "right" and not self.down:
                if not self.window.is_active():
                    self.window.activate(timestamp())
                self.send(6, 0, 0, x, y)
                self.send(4, 3, 0, x, y)
                self.send(5, 3, 1024, x, y)
            elif kind == "down":
                if not self.window.is_active():
                    self.window.activate(timestamp())
                self.send(6, 0, 0, x, y)
                self.send(4, 1, 0, x, y)
                self.down = True
            elif self.down and kind == "move":
                self.send(6, 0, 256, x, y)
            elif self.down:
                self.send(5, 1, 256, x if kind == "up" else -1, y if kind == "up" else -1)
                self.down = False
        flush(self.display)


def main(request=None, allow_control=False):
    Gst.init(None)
    screen = Wnck.Screen.get_default()
    screen.force_update()
    panel = Gtk.Window(title="Ultima · Share an application")
    panel.set_border_width(18)
    panel.set_default_size(440, -1)
    panel.connect("destroy", Gtk.main_quit)
    box = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=12)
    panel.add(box)
    note = Gtk.Label(xalign=0)
    note.set_line_wrap(True)
    box.add(note)
    picker = Gtk.ComboBoxText()
    box.add(picker)
    control = Gtk.CheckButton(label="Allow clicks, scrolling and basic typing (experimental)")
    box.add(control)
    refresh = Gtk.Button(label="Refresh running windows")
    box.add(refresh)
    share = Gtk.Button(label="Share selected window")
    box.add(share)
    stop = Gtk.Button(label="Cancel")
    stop.connect("clicked", lambda *_: Gtk.main_quit())
    box.add(stop)
    launchers = Gtk.Box(spacing=8)
    box.add(launchers)

    def launch(_, path):
        # Only the fixed local launcher list is accepted, with no user-supplied arguments.
        try:
            subprocess.Popen([path], stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL,
                             stderr=subprocess.DEVNULL, start_new_session=True)
            note.set_text("Once the app opens, refresh and select its window.")
        except OSError:
            note.set_text("Open the app manually, then refresh.")

    for name, path in LAUNCH.values():
        if os.path.isfile(path) and os.access(path, os.X_OK):
            button = Gtk.Button(label="Open " + name)
            button.connect("clicked", launch, path)
            launchers.add(button)

    choices = []
    current = None
    data = b""

    def populate(*_):
        picker.remove_all()
        choices.clear()
        screen.force_update()
        for window in screen.get_windows_stacked():
            name = APPS.get((window.get_class_group_name() or "").lower())
            if name and window.get_window_type() == Wnck.WindowType.NORMAL and not window.is_minimized():
                choices.append((window, name))
                picker.append_text(name + "   —   " + (window.get_name() or "")[:55])
        share.set_sensitive(False)
        note.set_text("Choose a visible Telegram, Chrome, Chromium or Android Studio window. "
                      "All confirmed devices on your account can watch everything in that window, including changes of tab or chat. "
                      "Separate dialogs are excluded. The app uses one of two shared screen slots." if choices else
                      "Open or restore Telegram, Chrome, Chromium or Android Studio on this PC, then refresh.")

    def begin(*_):
        nonlocal current
        try:
            if current or picker.get_active() < 0:
                return
            window, name = choices[picker.get_active()]
            if (window not in screen.get_windows() or window.is_minimized() or
                    APPS.get((window.get_class_group_name() or "").lower()) != name):
                return populate()
            current = Window(window.get_xid(), control.get_active())
            w, h = current.size
            for widget in (picker, control, share, refresh, launchers):
                widget.hide()
            stop.set_label("Stop sharing")
            mode = "control allowed" if current.control else "view only"
            note.set_text(f"Sharing {name} · {mode}\nMinimizing or closing the source ends sharing.")
            print(f"{name}|{w}|{h}|{int(current.control)}", flush=True)
        except Exception:
            os._exit(1)

    def tick():
        interval = 1000 // current.profile[2] if current and current.streaming else 83
        if interval != tick.interval:
            tick.interval = interval
            GLib.timeout_add(interval, tick)
            return False
        try:
            if current:
                if not current.valid():
                    Gtk.main_quit()
                    return False
                if current.streaming:
                    try:
                        encoded = current.encode()
                        current.failures = 0
                        if encoded is None:
                            return True
                        key, packet = encoded
                    except RuntimeError:
                        current.reset()
                        current.failures += 1
                        if current.failures > 3:
                            raise
                        return True
                    sys.stdout.buffer.write(struct.pack(">I?", len(packet), key) + packet)
                    sys.stdout.buffer.flush()
            return True
        except Exception:
            os._exit(1)

    def receive(*_):
        nonlocal data
        chunk = os.read(0, 4096)
        if not chunk:
            Gtk.main_quit()
            return False
        data += chunk
        while b"\n" in data:
            command, data = data.split(b"\n", 1)
            if current:
                current.command(command.decode("ascii"))
        return True

    picker.connect("changed", lambda *_: share.set_sensitive(picker.get_active() >= 0))
    refresh.connect("clicked", populate)
    share.connect("clicked", begin)
    populate()
    panel.show_all()
    if request is not None:
        # The PC granted access to this application for this Ultima session. Never
        # substitute another window class or expose titles to the requesting shell.
        name, path = LAUNCH[request]
        deadline = time.monotonic() + 40
        picker.hide()
        control.hide()
        control.set_active(allow_control)
        refresh.hide()
        share.hide()
        launchers.hide()
        note.set_text(f"Opening {name} from an Ultima terminal…")
        opened = False

        def find():
            nonlocal opened
            if time.monotonic() > deadline:
                os._exit(1)
            screen.force_update()
            matches = [w for w in screen.get_windows_stacked()
                       if APPS.get((w.get_class_group_name() or "").lower()) == name
                       and w.get_window_type() == Wnck.WindowType.NORMAL]
            if not matches:
                if not opened:
                    opened = True
                    launch(None, path)
                return True
            target = matches[-1]
            if target.is_minimized():
                target.unminimize(timestamp())
                return True
            choices.clear()
            picker.remove_all()
            choices.append((target, name))
            picker.append_text(name)
            picker.set_active(0)
            begin()
            return current is None

        GLib.timeout_add(350, find)
    GLib.io_add_watch(0, GLib.IO_IN | GLib.IO_HUP, receive)
    tick.interval = 83
    GLib.timeout_add(tick.interval, tick)
    Gtk.main()
    if current:
        current.reset()


if __name__ == "__main__":
    if len(sys.argv) == 1:
        main()
    elif len(sys.argv) == 3 and sys.argv[1] in LAUNCH and sys.argv[2] in ("view", "control"):
        main(sys.argv[1], sys.argv[2] == "control")
    else:
        sys.exit(2)
