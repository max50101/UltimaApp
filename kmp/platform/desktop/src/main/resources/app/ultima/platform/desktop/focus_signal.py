"""One bounded, unprivileged signal operation. Never resolves a target by name."""
import os
import signal
import sys


def main():
    action, raw_pid, expected_start, expected_exe, expected_boot = sys.argv[1:]
    pid = int(raw_pid)
    signals = {"TERM": signal.SIGTERM, "KILL": signal.SIGKILL, "CONT": signal.SIGCONT}
    if action not in signals or pid <= 1:
        return 3
    descriptor = None
    try:
        descriptor = os.pidfd_open(pid)
        if open("/proc/sys/kernel/random/boot_id").read().strip() != expected_boot:
            return 2
        if os.stat(f"/proc/{pid}").st_uid != os.getuid():
            return 3
        fields = open(f"/proc/{pid}/stat").read().rsplit(") ", 1)[1].split()
        if fields[19] != expected_start:
            return 2
        if action != "CONT" and (os.path.realpath(f"/proc/{pid}/exe") != expected_exe or
                                 not os.path.samefile(f"/proc/{pid}/exe", expected_exe)):
            return 2
        signal.pidfd_send_signal(descriptor, signals[action])
        return 0
    except ProcessLookupError:
        return 2
    except FileNotFoundError:
        return 2
    except (PermissionError, OSError, AttributeError):
        return 3
    finally:
        if descriptor is not None:
            os.close(descriptor)


if __name__ == "__main__":
    sys.exit(main())
