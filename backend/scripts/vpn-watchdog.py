"""Sample the Ultima host and optionally recover a stalled desktop AmneziaVPN client."""
import hashlib
import http.client
import ipaddress
import json
import os
from pathlib import Path
import re
import signal
import ssl
import subprocess
import sys
import time
from datetime import datetime, timezone


def run(*command):
    return subprocess.run(command, timeout=4, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                          text=True, check=False)


def vpn_probe(interface, address, peer, assigned):
    if address not in assigned.get(interface, set()):
        return "missing-address"
    if any(peer in addresses for addresses in assigned.values()):
        return "local-target"
    # Binding the device prevents a fallback through a different route on disconnect.
    result = run("/usr/bin/ping", "-4", "-n", "-c", "1", "-W", "2", "-I", interface, peer)
    return {0: "ok", 1: "no-reply"}.get(result.returncode, "probe-error")


def backend_health(host, port, certificate):
    try:
        trust = ssl.create_default_context(cafile=certificate)
    except OSError:
        return "certificate-file-error"
    connection = http.client.HTTPSConnection(host, port, timeout=3, context=trust)
    try:
        connection.request("GET", "/health")
        response = connection.getresponse()
        if response.status != 200:
            return "http-error"
        data = json.loads(response.read(1025))
        return "ok" if isinstance(data, dict) and data.get("status") == "ok" else "unexpected-response"
    except ssl.SSLError:
        return "tls-error"
    except (OSError, http.client.HTTPException):
        return "unreachable"
    except ValueError:
        return "unexpected-response"
    finally:
        connection.close()


def observe():
    interface = os.environ["VPN_INTERFACE"]
    network = ipaddress.IPv4Network(os.environ["VPN_SUBNET"])
    address, host, peer = (ipaddress.IPv4Address(os.environ[name])
                           for name in ("VPN_IP", "LAN_IP", "VPN_PROBE"))
    port = int(os.environ["HTTPS_PORT"])
    if (address not in network or peer not in network or not network.is_private or
            peer in (address, host) or not host.is_private or not 1 <= port <= 65535):
        raise ValueError("Check the private VPN and LAN settings")
    address, host, peer = map(str, (address, host, peer))
    links = run("/usr/bin/ip", "-j", "-4", "address", "show", "up")
    if links.returncode:
        raise RuntimeError("Cannot read local interfaces")
    assigned = {link["ifname"]: {info["local"] for info in link["addr_info"]}
                for link in json.loads(links.stdout)}
    listeners = run("/usr/bin/ss", "-H", "-4", "-ltn", "sport", "=", f":{port}")
    endpoint = f"{address}%{interface}:{port}"
    listening = any(line.split()[3:4] == [endpoint] for line in listeners.stdout.splitlines())
    bridge = "probe-error" if listeners.returncode else ("ok" if listening else "no-listener")
    api = "missing-lan-address"
    if any(host in addresses for addresses in assigned.values()):
        api = backend_health(host, port, Path.home() / ".config/ultima/vpn-watchdog.crt")
    return {"vpn": vpn_probe(interface, address, peer, assigned), "bridge": bridge, "api": api}


def update(previous, checks, now):
    # A pause, suspend or reboot cannot count as evidence of a sustained outage.
    if not 0 <= now - previous.get("sample", -100) <= 65:
        previous = {}
    since = {key: previous.get("since", {}).get(key, now)
             for key, value in checks.items() if value != "ok"}
    down = sorted(key for key, start in since.items() if now - start >= 90)
    changed = previous.get("checks") != checks or previous.get("down") != down
    return {"sample": now, "checks": checks, "since": since, "down": down}, changed


def prepare_sample(previous, checks, now, suspended):
    # CLOCK_BOOTTIME includes suspend. A timer delay alone is not a wake event.
    woke = suspended - previous.get("suspended", suspended) >= 2
    was_connected = previous.get("checks", {}).get("vpn") == "ok"
    if woke or not 0 <= now - previous.get("sample", -100) <= 65:
        # Keep ownership across suspend so a user-closed client stays closed.
        previous = {"startup": "desktop"} if previous.get("startup") == "desktop" else {}
    state, _ = update(previous, checks, now)
    state["suspended"] = suspended
    if checks["vpn"] == "missing-address" and ((woke and was_connected) or previous.get("wake_missing")):
        state["wake_missing"] = True
    return previous, state


CLIENT = Path("/opt/AmneziaVPN/bin/AmneziaVPN")
PROFILE = Path.home() / ".config/AmneziaVPN.ORG/AmneziaVPN.conf"
BACKOFF = (120, 300, 600, 1800)
BOOT_UNIT = "ultima-amnezia-boot.service"
DESKTOP_UNIT = "ultima-amnezia.service"


def profile():
    # Keep only a digest of the server identifier and its position, never VPN credentials.
    fields = {}
    with PROFILE.open("rb") as settings:
        for line in settings:
            key, _, value = line.strip().partition(b"=")
            if key in (b"defaultServerIndex", b"defaultServerId"):
                fields[key] = value
    index = fields.get(b"defaultServerIndex", b"")
    identity = fields.get(b"defaultServerId", b"")
    if not re.fullmatch(rb"[0-9]{1,4}", index) or not identity:
        raise ValueError("No selected Amnezia profile")
    return index.decode() + ":" + hashlib.sha256(identity).hexdigest()


def client_pid():
    result = run("/usr/bin/pgrep", "-u", str(os.getuid()), "-x", "AmneziaVPN")
    if result.returncode == 1:
        return None
    if result.returncode or not result.stdout.strip().isdigit():
        raise RuntimeError("Cannot identify a unique Amnezia client")
    pid = int(result.stdout)
    if Path(f"/proc/{pid}/exe").readlink() != CLIENT:
        raise RuntimeError("Unexpected Amnezia client path")
    return pid


def private_display(pid):
    return any(line.endswith("/" + BOOT_UNIT) for line in Path(f"/proc/{pid}/cgroup").read_text().splitlines())


def client_intent(pid):
    # Limit the query to the current process. Never log client output or server IDs.
    events = ('VpnProtocol::setConnectionState "|Reconnect triggered[.] Reconnecting to the server|'
              'Trying to connect to VPN|Parse command: (disconnected|connected)')
    scope = [f"_PID={pid}", "_COMM=AmneziaVPN"]
    if private_display(pid):
        # xvfb-run owns the journal stream. Restrict its logs to this invocation.
        invocation = run("/usr/bin/systemctl", "--user", "show", BOOT_UNIT, "-p", "InvocationID", "--value")
        identifier = invocation.stdout.strip()
        if invocation.returncode or not re.fullmatch("[0-9a-f]{32}", identifier):
            return False
        scope = [f"_SYSTEMD_USER_UNIT={BOOT_UNIT}", f"_SYSTEMD_INVOCATION_ID={identifier}"]
    result = run("/usr/bin/journalctl", "--user", "-b", *scope, "--no-pager",
                 "-o", "cat", "-g", events, "-n", "1")
    if result.returncode:
        return False
    return bool(re.search(r'VpnProtocol::setConnectionState "(Connected|Connecting|Reconnecting)"|'
                          r'Reconnect triggered[.] Reconnecting to the server|Trying to connect to VPN|'
                          r'Parse command: connected\b', result.stdout))


def received():
    try:
        return int((Path("/sys/class/net") / os.environ["VPN_INTERFACE"] / "statistics/rx_bytes").read_text())
    except FileNotFoundError:
        return None


def unit_state(unit, user=True):
    scope = ["--user"] if user else []
    result = run("/usr/bin/systemctl", *scope, "is-active", unit)
    return result.stdout.strip()


def schedule_relaunch(target=DESKTOP_UNIT, handoff=False):
    # This timer belongs to the user manager and survives loss of this job or its connection.
    unit = run("/usr/bin/systemctl", "--user", "show", target,
               "-p", "LoadState", "-p", "CanStart")
    if unit.returncode or not {"LoadState=loaded", "CanStart=yes"}.issubset(unit.stdout.splitlines()):
        return False
    delay = "2s" if handoff else "12s"
    return run("/usr/bin/systemd-run", "--user", "--collect", f"--on-active={delay}",
               "--timer-property=AccuracySec=1s", "--timer-property=RemainAfterElapse=no",
               "/usr/bin/systemctl", "--user", "start", target).returncode == 0


def restart_client(pid, handoff=False):
    # Amnezia 5.0.3 handles SIGTERM via signalfd on its main thread. A process-wide
    # signal can instead terminate an unmasked worker and leave the old tunnel alive.
    # Linux 6.9+ defines PIDFD_THREAD as O_EXCL. Older kernels fail closed.
    with os.fdopen(os.pidfd_open(pid, getattr(os, "PIDFD_THREAD", os.O_EXCL)), "rb", buffering=0) as handle:
        if client_pid() != pid or profile() != os.environ["AMNEZIA_PROFILE"] or not client_intent(pid):
            return "client-changed"
        desktop = unit_state("graphical-session.target")
        if handoff and (desktop != "active" or not private_display(pid)):
            return "client-changed"
        if desktop == "active":
            target = DESKTOP_UNIT
        elif (desktop == "inactive" and os.environ.get("AMNEZIA_BOOT") == "1"
              and unit_state(BOOT_UNIT) == "active"):
            target = BOOT_UNIT
        else:
            return "no-desktop"
        if not schedule_relaunch(target, handoff=handoff):
            return "schedule-failed"
        signal.pidfd_send_signal(handle.fileno(), signal.SIGTERM)
        return "relaunch-scheduled"


def launch(boot=False):
    if boot and (os.environ.get("AMNEZIA_BOOT") != "1" or unit_state("graphical-session.target") != "inactive"):
        raise SystemExit("Boot launch skipped: disabled or desktop starting")
    selected = os.environ.get("AMNEZIA_PROFILE")
    if not selected or profile() != selected or client_pid() is not None:
        raise SystemExit("Recovery skipped: client already running or profile changed")
    os.execv(CLIENT, [str(CLIENT), "--autostart", "--connect", selected.split(":")[0]])


def startup(previous, state):
    # The runtime directory is removed at shutdown. Once the desktop has taken
    # ownership, leave manual disconnects and logouts alone for the rest of this boot.
    if previous.get("startup") == "desktop":
        return "desktop"
    if profile() != os.environ["AMNEZIA_PROFILE"]:
        return "profile-changed"
    desktop = unit_state("graphical-session.target")
    if desktop not in ("active", "inactive"):
        return "session-transition"
    pid = client_pid()
    boot = unit_state(BOOT_UNIT)
    if desktop == "active" and boot == "active":
        if pid is None:
            return "handoff-wait"
        # Only the client on our private display can be handed over.
        if not private_display(pid):
            return "other-client"
        return "handoff-" + restart_client(pid, handoff=True)
    if pid is not None:
        return "desktop" if desktop == "active" else "private-display"
    if boot not in ("inactive", "failed") or state["checks"]["vpn"] != "missing-address":
        return "waiting"
    if state["checks"]["api"] == "missing-lan-address" or unit_state("AmneziaVPN.service", user=False) != "active":
        return "waiting-for-network"
    if received() is not None:
        return "different-interface-address"
    target = DESKTOP_UNIT if desktop == "active" else BOOT_UNIT
    result = run("/usr/bin/systemctl", "--user", "--no-block", "start", target)
    return "starting" if result.returncode == 0 else "start-failed"


def recover_bridge(previous, state):
    # An interface replacement can leave a live process without its listener.
    # Never start a manually stopped bridge or restart the VPN for this fault.
    if state["checks"]["bridge"] != "no-listener":
        return "ready" if state["checks"]["bridge"] == "ok" else "bridge-probe-error"
    now = state["sample"]
    state["bridge_retry"] = previous.get("bridge_retry", 0)
    if state["checks"]["api"] != "ok" or now - state["since"]["bridge"] < 15:
        return "bridge-waiting"
    if now < state["bridge_retry"]:
        return "bridge-cooldown"
    if unit_state("ultima-vpn.service") != "active":
        return "bridge-inactive"
    if observe() != state["checks"]:
        return "bridge-recheck-changed"
    state["bridge_retry"] = now + 120
    result = run("/usr/bin/systemctl", "--user", "--no-block", "try-restart", "ultima-vpn.service")
    return "bridge-restart-scheduled" if result.returncode == 0 else "bridge-restart-failed"


def uplink_available():
    # A full tunnel may itself block NetworkManager's connectivity check.
    # "limited" alone is not evidence that the physical network is down.
    result = run("/usr/bin/nmcli", "-g", "CONNECTIVITY", "general")
    return result.returncode == 0 and result.stdout.strip() in ("full", "limited")


def interface_conflict():
    # A tunnel can survive suspend without an address. RX statistics only
    # establish that the device exists. Check even administratively down links.
    interface, expected = os.environ["VPN_INTERFACE"], os.environ["VPN_IP"]
    result = run("/usr/bin/ip", "-j", "address", "show")
    if result.returncode:
        return "interface-unknown"
    links = json.loads(result.stdout)
    target = next((link for link in links if link["ifname"] == interface), None)
    if not target or "flags" not in target or "addr_info" not in target:
        return "interface-unknown"
    for link in links:
        for info in link["addr_info"]:
            if info["family"] != "inet":
                continue
            if link["ifname"] == interface:
                if info["local"] != expected:
                    return "different-interface-address"
                if "UP" in link["flags"]:
                    return "recheck-changed"
            elif info["local"] == expected:
                return "different-interface-address"
    return None


def recover(previous, state):
    now = state["sample"]
    incoming = received()
    state["rx"] = incoming
    if state["checks"]["vpn"] == "ok":
        return recover_bridge(previous, state)
    # A looping reconnect may repeatedly destroy and recreate an idle interface.
    # Losing a counter or observing a new zero counter is not received traffic.
    if (incoming and previous.get("rx") != incoming) or now - previous.get("sample", -100) > 65:
        state["quiet_since"] = now
    else:
        state["quiet_since"] = previous.get("quiet_since", now)
    state["attempts"] = previous.get("attempts", 0)
    state["next_try"] = previous.get("next_try", 0)
    if state["checks"]["vpn"] not in ("missing-address", "no-reply"):
        return "probe-error"
    wait = 30 if state.get("wake_missing") and not state["attempts"] else 90
    if now - state["since"].get("vpn", now) < wait or now - state["quiet_since"] < wait:
        return "waiting"
    if now < state["next_try"]:
        return "cooldown"
    if state["checks"]["api"] == "missing-lan-address":
        return "no-lan"
    if not uplink_available():
        return "waiting-for-network"
    if profile() != os.environ["AMNEZIA_PROFILE"]:
        return "different-profile"
    pid = client_pid()
    if pid is None or not client_intent(pid):
        return "off-or-unknown"
    # Check again immediately before acting. Received traffic outweighs a missing ICMP reply.
    if observe()["vpn"] != state["checks"]["vpn"] or received() != incoming:
        state["quiet_since"] = now
        return "recheck-changed"
    if incoming is not None and state["checks"]["vpn"] == "missing-address":
        conflict = interface_conflict()
        if conflict:
            return conflict
    delay = BACKOFF[min(state["attempts"], len(BACKOFF) - 1)]
    state["attempts"] += 1
    state["next_try"] = now + delay
    return restart_client(pid)


# The local Compose registration also used by LocalDockerServer pins this host,
# certificate and Compose directory. Never take a container name from the network.
CONFIG = Path.home() / ".config/ultima"
HOST_FILE = CONFIG / "host-access"


def host_options():
    try:
        return set(HOST_FILE.read_text().splitlines())
    except (OSError, UnicodeError):
        return set()


def containers():
    origin, pin, directory = (CONFIG / "lan-host").read_text().splitlines()
    certificate = ssl.PEM_cert_to_DER_cert((CONFIG / "vpn-watchdog.crt").read_text())
    if "LAN_IP" in os.environ and origin != "https://{}:{}".format(os.environ["LAN_IP"], os.environ.get("HTTPS_PORT")):
        raise ValueError("Host origin mismatch")
    if not directory or not origin.startswith("https://") or hashlib.sha256(certificate).hexdigest() != pin:
        raise ValueError("Host certificate mismatch")
    fmt = ('{{.Id}}|{{.State.Running}}|{{with index .State "Health"}}{{.Status}}{{end}}|'
           '{{index .Config.Labels "com.docker.compose.service"}}|'
           '{{index .Config.Labels "com.docker.compose.project.working_dir"}}')
    result = run("/usr/bin/docker", "inspect", "--type", "container", "--format", fmt,
                 "backend-backend-1", "backend-database-1")
    rows = result.stdout.splitlines()
    if result.returncode or len(rows) != 2:
        raise RuntimeError("Cannot inspect the local stack")
    values = {}
    for service, row in zip(("backend", "database"), rows):
        identifier, running, health, name, project = row.split("|", 4)
        if name != service or project != directory or not re.fullmatch("[a-f0-9]{64}", identifier):
            raise ValueError("Container registration mismatch")
        values[service] = (identifier, running == "true", health)
    return values


def desktop_state():
    result = run("/usr/bin/systemctl", "--user", "show", "ultima.service", "-p", "MainPID", "--value")
    pid = result.stdout.strip()
    if result.returncode or not pid.isdigit() or int(pid) < 2:
        return "inactive", None
    status = Path(os.environ["XDG_RUNTIME_DIR"]) / f"ultima-host-heartbeat-{pid}"
    if not status.is_file():
        return "unknown", None
    fields = status.read_text().split()
    if len(fields) != 3 or fields[0] != pid:
        return "unknown", None
    if not fields[1].isdigit() or int(fields[1]) <= 0:
        return "unknown", None
    if time.monotonic() - int(fields[1]) < 90:
        return "ok", pid
    # A stalled worker must never take an open shell, emulator or app share with it.
    if fields[2] != "0":
        return "busy", pid
    # A previous instance could have left a stale heartbeat before PID reuse.
    process = Path("/proc", pid)
    if status.stat().st_mtime < process.stat().st_ctime:
        return "unknown", None
    threads = list((process / "task").iterdir())
    if not threads or any((thread / "children").read_text().strip() for thread in threads):
        return "busy", pid
    return "stalled", pid


def restart_backend(identifier):
    return run("/usr/bin/systemd-run", "--user", "--collect", "--quiet",
               "/usr/bin/docker", "restart", "--time", "10", identifier).returncode == 0


def host_health(previous, state):
    checks = state["checks"]
    now = state["sample"]
    automatic = "recovery" in host_options()
    try:
        stack = containers()
        identifier, running, _ = stack["backend"]
        _, db_running, health = stack["database"]
        checks["database"] = ("ok" if health == "healthy" else "unhealthy") if db_running else "stopped"
    except (OSError, ValueError, RuntimeError, subprocess.TimeoutExpired):
        checks["database"] = "unknown"
        running = False
    try:
        app, pid = desktop_state()
    except (OSError, ValueError, subprocess.TimeoutExpired):
        app, pid = "unknown", None
    checks["desktop"] = app
    # Record separately from VPN probe timers. A failed component may not
    # trigger recovery of a healthy one. Limit to two attempts per outage.
    for key, failed, identity in (
        ("backend", running and checks["database"] == "ok" and
         checks["api"] in ("unreachable", "http-error", "unexpected-response"), identifier if running else None),
        ("desktop", app == "stalled", pid),
    ):
        old = previous.get("host_" + key, {})
        if not automatic:
            continue
        if not failed:
            # Unknown samples and short transitions through a stopped unit cannot
            # reset the attempt budget. Only a genuinely healthy sample can.
            healthy = checks["api"] == "ok" if key == "backend" else app == "ok"
            if old and not healthy:
                state["host_" + key] = dict(old, since=now)
            continue
        entry = dict(old) if old.get("id") == identity else {"id": identity, "since": now, "attempts": 0}
        if key == "desktop" and old:
            entry.update(attempts=old["attempts"], next=old["next"])
        state["host_" + key] = entry
        if entry["attempts"] >= 2 or now < entry.get("next", 0):
            continue
        if key == "backend" and now - entry["since"] < 90:
            continue
        entry["attempts"] += 1
        entry["next"] = now + 300
        try:
            if key == "backend":
                if observe()["api"] != checks["api"] or containers() != stack:
                    continue
                started = restart_backend(identity)
            else:
                if desktop_state() != ("stalled", identity):
                    continue
                started = run("/usr/bin/systemctl", "--user", "--no-block",
                              "try-restart", "ultima.service").returncode == 0
            print("Host recovery", key, "scheduled" if started else "failed")
        except (OSError, ValueError, RuntimeError, subprocess.TimeoutExpired):
            print("Host recovery", key, "unavailable")
    if checks["database"] in ("unhealthy", "stopped") and unit_state("graphical-session.target") == "active":
        state["db_alert"] = previous.get("db_alert", 0)
        if now >= state["db_alert"]:
            state["db_alert"] = now + 1800
            run("/usr/bin/notify-send", "--app-name=Ultima", "Database unavailable",
                "Check the PostgreSQL container on this computer. Automatic database restart is disabled.")


def cpu_sample():
    fields = list(map(int, Path("/proc/stat").read_text().splitlines()[0].split()[1:9]))
    return sum(fields), sum(fields[3:5])


def desktop_session():
    """Report only the local LightDM seat. Never select another user's session."""
    unknown = ("DESKTOP_UNKNOWN", None)
    try:
        seat = run("/usr/bin/loginctl", "show-seat", "seat0", "-p", "Sessions", "-p", "ActiveSession")
        if seat.returncode:
            return unknown
        props = dict(line.split("=", 1) for line in seat.stdout.splitlines())
        ids = props.get("Sessions", "").split()
        active = props.get("ActiveSession")
        if active not in ids or len(ids) > 16 or not all(re.fullmatch(r"[a-zA-Z0-9]{1,32}", s) for s in ids):
            return unknown
        sessions = run("/usr/bin/loginctl", "show-session", *ids, "-p", "Id", "-p", "Seat", "-p", "User",
                       "-p", "Class", "-p", "Type", "-p", "Active", "-p", "LockedHint", "-p", "Remote",
                       "-p", "Service", "-p", "State")
        if sessions.returncode:
            return unknown
        rows = [dict(line.split("=", 1) for line in block.splitlines())
                for block in sessions.stdout.strip().split("\n\n")]
        if {s.get("Id") for s in rows} != set(ids):
            return unknown
        current = next(s for s in rows if s["Id"] == active)
        if (current.get("Seat") != "seat0" or current.get("Remote") != "no" or
                current.get("Active") != "yes" or current.get("State") != "active"):
            return unknown
        own = [s for s in rows if s.get("Class") == "user" and s.get("User") == str(os.getuid())
               and s.get("Seat") == "seat0" and s.get("Remote") == "no" and s.get("Service") == "lightdm"
               and s.get("Type") in ("x11", "wayland") and s.get("State") in ("active", "online")]
        if current.get("Class") == "greeter" and current.get("Service") == "lightdm-greeter":
            if any(s.get("LockedHint") == "yes" for s in own):
                return "DESKTOP_LOCKED", None
            return "DESKTOP_GREETER", None
        if current in own:
            if current.get("LockedHint") == "yes":
                return "DESKTOP_LOCKED", None
            if current.get("LockedHint") == "no":
                return "DESKTOP_SIGNED_IN", active
    except (OSError, ValueError, subprocess.TimeoutExpired):
        pass
    return unknown


def desktop_console(options):
    # Opt in once on the PC. Never forward a URI, server override or password.
    entries = [line.removeprefix("rustdesk-id=") for line in options if line.startswith("rustdesk-id=")]
    if "monitor" in options and len(entries) == 1 and re.fullmatch(r"[0-9]{6,12}", entries[0]):
        return "RUSTDESK_" + entries[0]
    return None


def host_report():
    # Send only bounded metrics and capability names. Never return command output.
    state = {}
    try:
        state = json.loads((Path(os.environ["XDG_RUNTIME_DIR"]) / "ultima-vpn-watchdog.json").read_text())
    except (OSError, ValueError):
        pass
    fresh = 0 <= time.clock_gettime(time.CLOCK_BOOTTIME) - state.get("sample", -100) <= 75
    checks = state.get("checks", {}) if fresh else {}
    first, idle = cpu_sample()
    memory = {line.split(":")[0]: int(line.split()[1]) for line in Path("/proc/meminfo").read_text().splitlines()}
    disk = os.statvfs(Path.home())
    time.sleep(0.15)
    end, idle_end = cpu_sample()
    cpu = max(0, min(100, round(100 * (1 - (idle_end - idle) / max(1, end - first)))))
    options = host_options()
    # Keep the existing report width. Older clients ignore unknown capability names.
    desktop, session = desktop_session()
    allowed = [desktop]
    console = desktop_console(options)
    if console:
        allowed.append(console)
    if "desktop-lock" in options and session:
        allowed.append("LOCK_DESKTOP")
    if "controls" in options:
        if unit_state("ultima.service") == "active":
            allowed.append("RESTART_APP")
        if checks.get("database") == "ok":
            allowed.append("RESTART_SERVER")
    if "power" in options:
        for action in ("REBOOT", "POWER_OFF"):
            if power_allowed(action):
                allowed.append(action)
    def status(key):
        value = checks.get(key, "unknown")
        return value if re.fullmatch("[a-z-]{1,30}", value) else "unknown"
    print("|".join(map(str, [int(time.clock_gettime(time.CLOCK_BOOTTIME)), cpu,
                             (memory["MemTotal"] - memory["MemAvailable"]) // 1024,
                             memory["MemTotal"] // 1024, disk.f_bavail * disk.f_frsize // 1048576,
                             status("api"), status("database"), status("vpn"), status("bridge"),
                             "ok" if fresh else "stale", ",".join(allowed)])))


def power_allowed(action):
    method = {"REBOOT": "CanReboot", "POWER_OFF": "CanPowerOff"}[action]
    result = run("/usr/bin/busctl", "--system", "call", "org.freedesktop.login1",
                 "/org/freedesktop/login1", "org.freedesktop.login1.Manager", method)
    return result.returncode == 0 and result.stdout.strip() == 's "yes"'


def host_action(action):
    options = host_options()
    if "monitor" not in options:
        return False
    if action == "LOCK_DESKTOP" and "desktop-lock" in options:
        _, session = desktop_session()
        return bool(session) and run("/usr/bin/loginctl", "--no-ask-password", "lock-session", session).returncode == 0
    if action == "RESTART_SERVER" and "controls" in options:
        stack = containers()
        if not stack["backend"][1] or stack["database"][1:] != (True, "healthy"):
            return False
        command = ["/usr/bin/docker", "restart", "--time", "10", stack["backend"][0]]
    elif action == "RESTART_APP" and "controls" in options and unit_state("ultima.service") == "active":
        command = ["/usr/bin/systemctl", "--user", "try-restart", "ultima.service"]
    elif action in ("REBOOT", "POWER_OFF") and "power" in options and power_allowed(action):
        command = ["/usr/bin/systemctl", "--no-ask-password", "--check-inhibitors=yes",
                   "reboot" if action == "REBOOT" else "poweroff"]
    else:
        return False
    # Return the authenticated acknowledgement before disconnecting the caller.
    return run("/usr/bin/systemd-run", "--user", "--collect", "--on-active=5s",
               "--timer-property=AccuracySec=1s", "--timer-property=RemainAfterElapse=no",
               *command).returncode == 0


def main():
    status = Path(os.environ["XDG_RUNTIME_DIR"]) / "ultima-vpn-watchdog.json"
    try:
        previous = json.loads(status.read_text())
    except (FileNotFoundError, ValueError):
        previous = {}
    checks = observe()
    now = time.clock_gettime(time.CLOCK_BOOTTIME)
    previous, state = prepare_sample(previous, checks, int(now), round(now - time.monotonic()))
    changed = previous.get("down") != state["down"]
    if os.environ.get("AMNEZIA_PROFILE"):
        try:
            if os.environ.get("AMNEZIA_BOOT") == "1":
                state["startup"] = startup(previous, state)
            if state.get("startup", "").startswith("handoff-") or state.get("startup") == "starting":
                state["recovery"] = "starting"
            else:
                state["recovery"] = recover(previous, state)
        except (OSError, ValueError, RuntimeError, subprocess.TimeoutExpired) as error:
            state["recovery"] = "blocked-" + type(error).__name__
        changed |= state["recovery"] != previous.get("recovery") or state.get("startup") != previous.get("startup")
    if "monitor" in host_options():
        try:
            host_health(previous, state)
        except (OSError, ValueError, RuntimeError, subprocess.TimeoutExpired):
            print("Host monitoring unavailable")
        changed = changed or state.get("host_backend") != previous.get("host_backend") or state.get("host_desktop") != previous.get("host_desktop")
    changed |= previous.get("checks") != checks
    state["observed_utc"] = datetime.now(timezone.utc).isoformat(timespec="seconds")
    temporary = status.with_suffix(".tmp")
    temporary.write_text(json.dumps(state) + "\n")
    temporary.replace(status)
    if changed:
        summary = " ".join(f"{key}={value}" for key, value in checks.items())
        print("observe", summary, "sustained=" + (",".join(state["down"]) or "none"),
              "recovery=" + state.get("recovery", "disabled"), "startup=" + state.get("startup", "disabled"))


if __name__ == "__main__":
    if sys.argv[1:] == ["--launch"]:
        launch()
    elif sys.argv[1:] == ["--boot"]:
        launch(boot=True)
    elif sys.argv[1:] == ["--profile"]:
        print("AMNEZIA_PROFILE=" + profile())
    elif sys.argv[1:] == ["--host-report"]:
        host_report()
    elif len(sys.argv) == 3 and sys.argv[1] == "--host-action":
        raise SystemExit(0 if host_action(sys.argv[2]) else 1)
    elif len(sys.argv) == 1:
        main()
    else:
        raise SystemExit("Expected --launch, --boot, --profile or no arguments")
