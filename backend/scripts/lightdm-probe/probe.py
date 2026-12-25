"""Isolated LightDM/PAM smoke test. Never start the host display manager."""

import os
import pwd
import secrets
import signal
import struct
import subprocess
import sys
import time
from pathlib import Path

LAB = Path("/run/ultima-lab")
READY = Path("/home/ultima-probe/session-ready")


def display(args):
    # Xvfb does not accept the hardware seat and virtual terminal flags from Xorg.
    authority = args[args.index("-auth") + 1]
    os.execv("/usr/bin/Xvfb", ["Xvfb", args[0], "-screen", "0", "1280x800x24",
                               "-nolisten", "tcp", "-auth", authority])


def window():
    """Synthetic target for the unmodified Apps helper. No Telegram profile is used."""
    from Xlib import X, display

    connection = display.Display()
    screen = connection.screen()
    target = screen.root.create_window(
        0, 0, 420, 240, 0, screen.root_depth, X.InputOutput, X.CopyFromParent,
        background_pixel=screen.white_pixel, event_mask=X.ButtonPressMask | X.ButtonReleaseMask,
    )
    target.set_wm_class("ultima-probe", "TelegramDesktop")
    target.set_wm_name("Ultima test window")
    target.map()
    connection.flush()
    for expected in (X.ButtonPress, X.ButtonRelease):
        event = connection.next_event()
        while event.type not in (X.ButtonPress, X.ButtonRelease):
            event = connection.next_event()
        if (event.type, event.detail, event.event_x, event.event_y) != (expected, 1, 210, 120):
            raise RuntimeError("Incorrect mouse input")
    READY.touch(exist_ok=False)
    signal.pause()


def session():
    if os.getuid() != 1701 or os.environ.get("USER") != "ultima-probe" or Path.home() != READY.parent:
        raise RuntimeError("Unexpected session identity")
    subprocess.run(["xdpyinfo"], check=True, stdout=subprocess.DEVNULL)
    launcher = Path.home() / ".local/bin/Telegram/Telegram"
    launcher.parent.mkdir(parents=True)
    with launcher.open("x", encoding="ascii") as script:
        script.write("#!/bin/sh\nexec /usr/bin/python3 -I /opt/ultima-lab/probe.py window\n")
    launcher.chmod(0o700)
    subprocess.Popen(["jwm"])
    helper = subprocess.Popen(
        [sys.executable, "-I", "-u", "/opt/ultima-lab/application_window.py", "telegram", "control"],
        stdin=subprocess.PIPE, stdout=subprocess.PIPE,
    )
    if helper.stdout.readline() != b"Telegram|420|240|1\n":
        raise RuntimeError("Apps did not open the fixture")
    helper.stdin.write(b"watch\n")
    helper.stdin.flush()
    size, key = struct.unpack(">I?", helper.stdout.read(5))
    if not key or not 0 < size <= 1_000_000:
        raise RuntimeError("Missing video keyframe")
    frame = helper.stdout.read(size)
    if len(frame) != size or not frame.startswith(b"\x00\x00\x00\x01"):
        raise RuntimeError("Invalid H.264 stream")
    helper.stdin.write(b"down 0.5 0.5\nup 0.5 0.5\n")
    helper.stdin.flush()
    signal.pause()


def prepare_fixture():
    # Only the disposable greeter can read this single answer. No plaintext file.
    uid = pwd.getpwnam("lightdm").pw_uid
    LAB.mkdir(mode=0o711)
    events = LAB / "events"
    events.touch(mode=0o200, exist_ok=False)
    os.chown(events, uid, -1)
    fifo = LAB / "fixture"
    os.mkfifo(fifo, mode=0o400)
    channel = os.open(fifo, os.O_RDWR | os.O_NONBLOCK)
    os.chown(fifo, uid, -1)
    answer = secrets.token_urlsafe(32)
    subprocess.run(["chpasswd"], input=f"ultima-probe:{answer}\n", text=True, check=True)
    os.write(channel, (answer + "\n").encode("ascii"))
    return channel


def run():
    mounts = Path("/proc/mounts").read_text().splitlines()
    if os.getpid() != 1 or not any(line.split()[1:3] == ["/run", "tmpfs"] for line in mounts):
        raise SystemExit("Run as the container entrypoint with private tmpfs at /run")
    channel = prepare_fixture()
    Path("/run/dbus").mkdir(exist_ok=True)
    Path("/run/utmp").touch()
    subprocess.run(["dbus-daemon", "--system", "--fork", "--nopidfile"], check=True)
    manager = subprocess.Popen(["lightdm"])
    try:
        deadline = time.monotonic() + 25
        events = []
        while manager.poll() is None and time.monotonic() < deadline:
            clicked = READY.exists()
            events = (LAB / "events").read_text().splitlines()
            if clicked:
                if READY.stat().st_uid != 1701 or events != ["cancel", "deny", "authenticated"]:
                    raise RuntimeError("Session started out of order")
                print("PASS cancel, deny, authenticate, X11, Apps launch, H.264 keyframe, click")
                return
            if "failed" in events:
                break
            time.sleep(0.1)
        raise RuntimeError(f"LightDM or Apps probe failed after {len(events)} greeter events")
    finally:
        os.close(channel)
        manager.terminate()
        manager.wait(timeout=5)


if __name__ == "__main__":
    if not Path("/.dockerenv").exists() or Path(__file__) != Path("/opt/ultima-lab/probe.py"):
        raise SystemExit("Run in the disposable lab container only")
    if len(sys.argv) == 1:
        run()
    elif sys.argv[1] == "display":
        display(sys.argv[2:])
    elif sys.argv[1:] == ["session"]:
        session()
    elif sys.argv[1:] == ["window"]:
        window()
    else:
        raise SystemExit("Unknown mode")
