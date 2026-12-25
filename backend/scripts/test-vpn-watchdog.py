"""Offline VPN watchdog tests. No network changes or probes."""
import json
import os
from pathlib import Path
import runpy
import ssl
import subprocess
import tempfile
import unittest
from unittest.mock import patch

watchdog = runpy.run_path(str(Path(__file__).with_name("vpn-watchdog.py")))
update = watchdog["update"]
observe = watchdog["observe"]
ok = {"vpn": "ok", "api": "ok", "bridge": "ok"}
lost = dict(ok, vpn="no-reply")


class WatchdogTest(unittest.TestCase):
    def test_sustained_failure_and_recovery_only_log_transitions(self):
        state = {}
        events = []
        for second in range(0, 301, 30):
            state, changed = update(state, lost if 30 <= second < 270 else ok, second)
            if changed:
                events.append((second, state["down"]))
        self.assertEqual(events, [(0, []), (30, []), (120, ["vpn"]), (270, [])])
        self.assertEqual(state["since"], {})

    def test_short_loss_and_paused_monitor_do_not_trigger_outage(self):
        state = {}
        for second, checks in [(0, lost), (30, ok), (60, lost), (90, lost), (120, lost), (300, lost)]:
            state, _ = update(state, checks, second)
            self.assertEqual(state["down"], [])
        self.assertEqual(state["since"], {"vpn": 300})

    def test_component_timers_are_independent(self):
        state = {}
        for second in range(0, 121, 30):
            checks = dict(lost if second < 120 else ok, api="unreachable" if second >= 30 else "ok")
            state, _ = update(state, checks, second)
            if second == 90:
                self.assertEqual(state["down"], ["vpn"])
        self.assertEqual(state["down"], ["api"])

    def test_missing_interface_and_local_target_never_ping(self):
        probe = watchdog["vpn_probe"]
        with patch.dict(probe.__globals__, run=None):
            self.assertEqual(probe("tun0", "10.0.0.2", "10.0.0.1", {}), "missing-address")
            assigned = {"tun0": {"10.0.0.2"}, "other": {"10.0.0.1"}}
            self.assertEqual(probe("tun0", "10.0.0.2", "10.0.0.1", assigned), "local-target")

    @patch.dict(os.environ, VPN_INTERFACE="tun0", VPN_IP="10.0.0.2", VPN_SUBNET="10.0.0.0/24",
                VPN_PROBE="10.0.0.1", LAN_IP="192.168.1.5", HTTPS_PORT="8443")
    def test_connected_interface_and_healthy_api_cannot_hide_a_stuck_tunnel(self):
        def run(*argv):
            if argv[0] == "/usr/bin/ip":
                return subprocess.CompletedProcess(argv, 0, '[{"ifname":"tun0","addr_info":[{"local":"10.0.0.2"}]},'
                                                          '{"ifname":"lan","addr_info":[{"local":"192.168.1.5"}]}]')
            if argv[0] == "/usr/bin/ss":
                return subprocess.CompletedProcess(argv, 0, "LISTEN 0 100 10.0.0.2%tun0:8443 0.0.0.0:*")
            self.assertEqual(argv[0], "/usr/bin/ping")
            self.assertEqual(argv[-3:], ("-I", "tun0", "10.0.0.1"))
            return subprocess.CompletedProcess(argv, 1)
        with patch.dict(observe.__globals__, run=run, backend_health=lambda *_: "ok"):
            self.assertEqual(observe(), lost)
            with patch.dict(os.environ, VPN_PROBE="192.168.1.1"):
                with self.assertRaises(ValueError):
                    observe()

    def test_rejects_tls_failure_and_non_health_responses(self):
        with patch("ssl.create_default_context") as trust, patch("http.client.HTTPSConnection") as https:
            check = watchdog["backend_health"]
            connection = https.return_value
            response = connection.getresponse.return_value
            response.status = 200
            response.read.return_value = b'{"status":"error"}'
            self.assertEqual(check("host", 8443, "local.crt"), "unexpected-response")
            trust.assert_called_once_with(cafile="local.crt")
            connection.request.side_effect = ssl.SSLCertVerificationError()
            self.assertEqual(check("host", 8443, "local.crt"), "tls-error")


class RecoveryTest(unittest.TestCase):
    def setUp(self):
        self.recover = watchdog["recover"]
        self.env = patch.dict(os.environ, AMNEZIA_PROFILE="0:pin")
        self.env.start()
        self.addCleanup(self.env.stop)
        self.attempted = []
        self.rx = 0
        self.intent = True
        self.selected = "0:pin"
        self.checks = lost
        self.state = {}
        self.overrides = patch.dict(self.recover.__globals__, received=lambda: self.rx, uplink_available=lambda: True,
                                    profile=lambda: self.selected, client_pid=lambda: 42,
                                    client_intent=lambda pid: self.intent, observe=lambda: self.checks,
                                    restart_client=lambda pid: self.attempted.append(pid) or "scheduled")
        self.overrides.start()
        self.addCleanup(self.overrides.stop)

    def sample(self, second, checks=None):
        previous = self.state
        self.state, _ = update(previous, checks or self.checks, second)
        return self.recover(previous, self.state)

    def test_wait_for_physical_network(self):
        with patch.dict(self.recover.__globals__, uplink_available=lambda: False):
            for second in range(0, 181, 30):
                result = self.sample(second)
        self.assertEqual(result, "waiting-for-network")
        self.assertFalse(self.attempted)

    @patch.dict(os.environ, VPN_INTERFACE="amn0", VPN_IP="10.0.0.2")
    def test_connected_client_with_idle_interface_and_no_ipv4_can_recover(self):
        self.checks = dict(ok, vpn="missing-address", bridge="no-listener")
        self.rx = 200
        links = [{"ifname": "amn0", "flags": ["UP"], "addr_info": [{"family": "inet6", "local": "fe80::1"}]}]
        def run(*cmd):
            self.assertEqual(cmd, ("/usr/bin/ip", "-j", "address", "show"))
            return subprocess.CompletedProcess(cmd, 0, json.dumps(links))
        with patch.dict(self.recover.__globals__, run=run):
            for second in range(0, 121, 30):
                self.sample(second)
        self.assertEqual(self.attempted, [42])

    @patch.dict(os.environ, VPN_INTERFACE="amn0", VPN_IP="10.0.0.2")
    def test_suspend_then_connected_client_without_address_recovers_once_after_lan(self):
        prepare = watchdog["prepare_sample"]
        self.checks = dict(ok, vpn="missing-address", bridge="no-listener")
        previous = dict(sample=100, suspended=0, checks=ok, startup="desktop", rx=200)
        self.rx = 200
        # A long sleep, then LAN is missing on the first sample. The expected
        # IPv4 is still attached to a down link, which "ip address show up" omits.
        links = [{"ifname": "amn0", "flags": [], "addr_info": [{"family": "inet", "local": "10.0.0.2"}]}]
        result = subprocess.CompletedProcess([], 0, json.dumps(links))
        with patch.dict(self.recover.__globals__, run=lambda *_: result):
            for offset, expected in [(0, "waiting"), (31, "scheduled"), (61, "waiting"), (122, "cooldown")]:
                checks = self.checks if offset else dict(self.checks, api="missing-lan-address")
                prior, state = prepare(previous, checks, 27100 + offset, 27000)
                self.assertEqual(self.recover(prior, state), expected)
                self.assertEqual(prior.get("startup"), "desktop")
                previous = dict(state, startup="desktop")
        self.assertEqual(self.attempted, [42])
        _, restored = prepare(previous, ok, 27250, 27000)
        self.assertNotIn("wake_missing", restored)

    @patch.dict(os.environ, VPN_INTERFACE="amn0", VPN_IP="10.0.0.2")
    def test_recheck_respects_another_address_and_spontaneous_recovery(self):
        self.checks = dict(ok, vpn="missing-address")
        self.rx = 200
        for second in (0, 30, 60):
            self.sample(second)
        for address, expected in [("10.0.0.3", "different-interface-address"), ("10.0.0.2", "recheck-changed")]:
            links = [{"ifname": "amn0", "flags": ["UP"], "addr_info": [{"family": "inet", "local": address}]}]
            result = subprocess.CompletedProcess([], 0, json.dumps(links))
            with patch.dict(self.recover.__globals__, run=lambda *_: result):
                self.assertEqual(self.sample(self.state["sample"] + 30), expected)
        self.assertFalse(self.attempted)

    def test_timer_delay_or_unhealthy_pre_sleep_tunnel_do_not_shorten_wait(self):
        prepare = watchdog["prepare_sample"]
        for checks, suspended in [(ok, 0), (lost, 300)]:
            previous = dict(sample=100, suspended=0, checks=checks, startup="desktop")
            prior, state = prepare(previous, dict(ok, vpn="missing-address"), 450, suspended)
            self.assertNotIn("wake_missing", state)
            self.assertEqual(prior, {"startup": "desktop"})
            self.assertEqual(state["down"], [])

    def test_wait_then_backoff_and_recovery(self):
        retries = []
        for second in range(0, 1150, 30):
            if self.sample(second) == "scheduled":
                retries.append(second)
        self.assertEqual(retries, [90, 210, 510, 1110])
        self.assertEqual(self.state["next_try"], 2910)
        self.assertEqual(self.sample(1170, ok), "ready")
        self.assertEqual(self.attempted, [42] * 4)

    def test_blocked_icmp_with_other_incoming_traffic_does_not_interrupt_work(self):
        for second in range(0, 301, 30):
            self.rx += 10
            self.sample(second)
        self.assertEqual(self.attempted, [])

    def test_manual_disconnect_profile_change_and_recheck(self):
        self.rx = None
        self.intent = False
        self.checks = dict(lost, vpn="missing-address")
        for second in range(0, 120, 30):
            status = self.sample(second)
        self.assertEqual(status, "off-or-unknown")
        self.intent = True
        self.selected = "0:different"
        self.assertEqual(self.sample(120), "different-profile")
        self.selected = "0:pin"
        self.checks = ok
        self.assertEqual(self.sample(150, dict(lost, vpn="missing-address")), "recheck-changed")
        self.assertEqual(self.attempted, [])

    def test_server_outage_and_missing_lan_never_restart_vpn(self):
        for second in range(0, 181, 30):
            self.sample(second, dict(ok, api="unreachable", bridge="no-listener"))
        for second in range(210, 361, 30):
            self.sample(second, dict(lost, api="missing-lan-address"))
        self.assertEqual(self.attempted, [])

    def test_recreated_idle_interface_does_not_reset_the_wait(self):
        for second in (0, 30, 60, 90):
            self.rx = 0 if second % 60 == 0 else None
            self.checks = lost if self.rx == 0 else dict(lost, vpn="missing-address")
            self.sample(second)
        self.assertEqual(self.attempted, [42])

    def test_missing_bridge_rechecks_and_restarts_only_the_active_bridge_with_cooldown(self):
        self.checks = dict(ok, bridge="no-listener")
        with patch.dict(self.recover.__globals__, unit_state=lambda unit: "inactive", run=None):
            self.assertEqual(self.sample(0), "bridge-waiting")
            self.assertEqual(self.sample(30), "bridge-inactive")
        calls = []

        def run(*cmd):
            calls.append(cmd)
            return subprocess.CompletedProcess(cmd, 0)

        with patch.dict(self.recover.__globals__, unit_state=lambda unit: "active", run=run):
            with patch.dict(self.recover.__globals__, observe=lambda: ok):
                self.assertEqual(self.sample(60), "bridge-recheck-changed")
            self.assertEqual(self.sample(90), "bridge-restart-scheduled")
            self.assertEqual(self.sample(120), "bridge-cooldown")
            self.assertEqual(self.sample(150, ok), "ready")
        self.assertEqual(calls, [("/usr/bin/systemctl", "--user", "--no-block", "try-restart", "ultima-vpn.service")])
        self.assertFalse(self.attempted)

    def test_only_a_login_handoff_uses_the_short_relaunch_timer(self):
        schedule = watchdog["schedule_relaunch"]
        calls = []

        def run(*cmd):
            calls.append(cmd)
            return subprocess.CompletedProcess(cmd, 0, "LoadState=loaded\nCanStart=yes\n")

        with patch.dict(schedule.__globals__, run=run):
            self.assertTrue(schedule(handoff=True))
            self.assertIn("--on-active=2s", calls[-1])
            self.assertTrue(schedule())
            self.assertIn("--on-active=12s", calls[-1])

    def test_missing_service_cannot_schedule_a_relaunch(self):
        schedule = watchdog["schedule_relaunch"]
        def missing(*command):
            self.assertEqual(command[0], "/usr/bin/systemctl")
            return subprocess.CompletedProcess(command, 0, "LoadState=not-found\nCanStart=yes\n")
        with patch.dict(schedule.__globals__, run=missing):
            self.assertFalse(schedule())

    def test_client_launch_checks_the_profile_and_avoids_duplicates(self):
        launch = watchdog["launch"]
        with patch("os.execv") as launch_process:
            with self.assertRaises(SystemExit):
                launch()
            with patch.dict(launch.__globals__, client_pid=lambda: None):
                self.selected = "1:changed"
                with self.assertRaises(SystemExit):
                    launch()
                launch_process.assert_not_called()
                self.selected = "0:pin"
                launch()
                self.assertEqual(launch_process.call_args.args[1][-2:], ["--connect", "0"])

    def test_journal_requires_positive_evidence(self):
        intent = watchdog["client_intent"]
        for message, expected in [('VpnProtocol::setConnectionState "Disconnected"', False),
                                  ('Parse command: disconnected', False), ('', False),
                                  ('VpnProtocol::setConnectionState "Connected"', True),
                                  ('Reconnect triggered. Reconnecting to the server', True)]:
            result = subprocess.CompletedProcess([], 0, message)
            with patch.dict(intent.__globals__, run=lambda *_: result, private_display=lambda pid: False):
                self.assertEqual(intent(42), expected)

    def test_no_signal_if_relaunch_cannot_be_queued(self):
        restart = watchdog["restart_client"]
        with patch.dict(restart.__globals__, client_pid=os.getpid, schedule_relaunch=lambda target, handoff: False, unit_state=lambda unit: "active",
                        run=lambda *_: subprocess.CompletedProcess([], 0)), \
                patch("signal.pidfd_send_signal") as send:
            self.assertEqual(restart(os.getpid()), "schedule-failed")
            send.assert_not_called()


class BootTest(unittest.TestCase):
    def setUp(self):
        self.startup = watchdog["startup"]
        self.boot = watchdog["BOOT_UNIT"]
        self.desktop = watchdog["DESKTOP_UNIT"]
        self.states = {"graphical-session.target": "inactive", self.boot: "inactive",
                       "AmneziaVPN.service": "active"}
        self.checks = dict(ok, vpn="missing-address", bridge="no-listener")
        self.pid = None
        self.commands = []
        self.selected = "0:pin"
        self.env = patch.dict(os.environ, AMNEZIA_PROFILE=self.selected, AMNEZIA_BOOT="1")
        self.env.start()
        self.addCleanup(self.env.stop)

        def run(*cmd):
            self.commands.append(cmd)
            return subprocess.CompletedProcess(cmd, 0)
        self.overrides = patch.dict(self.startup.__globals__, run=run, client_pid=lambda: self.pid,
                                    profile=lambda: self.selected, received=lambda: None,
                                    unit_state=lambda name, **_: self.states[name])
        self.overrides.start()
        self.addCleanup(self.overrides.stop)

    def test_wait_for_lan_and_vpn_daemon_then_launch_once(self):
        self.assertEqual(self.startup({}, {"checks": dict(self.checks, api="missing-lan-address")}),
                         "waiting-for-network")
        self.states["AmneziaVPN.service"] = "inactive"
        self.assertEqual(self.startup({}, {"checks": self.checks}), "waiting-for-network")
        self.states["AmneziaVPN.service"] = "active"
        self.assertEqual(self.startup({}, {"checks": self.checks}), "starting")
        self.pid = 42
        self.states[self.boot] = "active"
        self.assertEqual(self.startup({}, {"checks": ok}), "private-display")
        self.assertEqual(self.commands, [("/usr/bin/systemctl", "--user", "--no-block", "start", self.boot)])

    def test_no_restart_after_manual_exit_and_no_profile_substitution(self):
        self.assertEqual(self.startup({"startup": "desktop"}, {"checks": self.checks}), "desktop")
        self.selected = "1:another"
        self.assertEqual(self.startup({}, {"checks": self.checks}), "profile-changed")
        self.assertFalse(self.commands)

    def test_handoff_only_for_the_managed_client(self):
        self.states["graphical-session.target"] = self.states[self.boot] = "active"
        self.pid = 12
        with patch.dict(self.startup.__globals__, private_display=lambda pid: False, restart_client=None):
            self.assertEqual(self.startup({}, {"checks": ok}), "other-client")
        with patch.dict(self.startup.__globals__, private_display=lambda pid: True,
                        restart_client=lambda pid, handoff: "relaunch-scheduled" if handoff else "wrong-timer"):
            self.assertEqual(self.startup({}, {"checks": ok}), "handoff-relaunch-scheduled")
        self.states[self.boot] = "inactive"
        self.assertEqual(self.startup({}, {"checks": ok}), "desktop")
        self.assertFalse(self.commands)

    def test_private_display_logs_are_scoped_to_the_current_invocation(self):
        def run(*cmd):
            if cmd[0] == "/usr/bin/systemctl":
                return subprocess.CompletedProcess(cmd, 0, "a" * 32)
            self.assertIn("_SYSTEMD_USER_UNIT=" + self.boot, cmd)
            self.assertIn("_SYSTEMD_INVOCATION_ID=" + "a" * 32, cmd)
            return subprocess.CompletedProcess(cmd, 0, 'VpnProtocol::setConnectionState "Connected"')
        with patch.dict(self.startup.__globals__, run=run, private_display=lambda pid: True):
            self.assertTrue(watchdog["client_intent"](42))

    def test_fast_login_and_race_do_not_start_hidden_client(self):
        self.states["graphical-session.target"] = "active"
        self.assertEqual(self.startup({}, {"checks": self.checks}), "starting")
        self.assertEqual(self.commands[-1][-1], self.desktop)
        with patch("os.execv") as launch:
            with self.assertRaises(SystemExit):
                watchdog["launch"](boot=True)
            launch.assert_not_called()


class DesktopSessionTest(unittest.TestCase):
    def test_console_only_allows_an_explicit_numeric_id(self):
        console = watchdog["desktop_console"]
        self.assertIsNone(console({"rustdesk-id=123456789"}))
        self.assertEqual(console({"monitor", "rustdesk-id=123456789"}), "RUSTDESK_123456789")
        for value in ("", "123", "123456789?password=x", "123456,REBOOT", "10.0.0.5", "１２３４５６"):
            self.assertIsNone(console({"monitor", "rustdesk-id=" + value}))
        self.assertIsNone(console({"monitor", "rustdesk-id=123456789", "rustdesk-id=234567890"}))

    def setUp(self):
        self.active = "c2"
        self.session = dict(Id="c2", User=str(os.getuid()), Seat="seat0", Class="user", Type="x11",
                            Active="yes", State="active", Remote="no", Service="lightdm", LockedHint="no")
        self.rows = [self.session]
        self.options = {"monitor"}
        self.commands = []
        self.probe = watchdog["desktop_session"]
        overrides = patch.dict(self.probe.__globals__, run=self.run_command, host_options=lambda: self.options)
        overrides.start()
        self.addCleanup(overrides.stop)

    def run_command(self, *args):
        self.assertEqual(args[0], "/usr/bin/loginctl")
        if args[1] == "show-seat":
            output = f"ActiveSession={self.active}\nSessions=" + " ".join(s["Id"] for s in self.rows)
        elif args[1] == "show-session":
            output = "\n\n".join("\n".join(f"{k}={v}" for k, v in row.items()) for row in self.rows)
        else:
            self.commands.append(args[1:])
            output = ""
        return subprocess.CompletedProcess(args, 0, stdout=output)

    def test_only_active_local_user_can_be_locked_with_opt_in(self):
        action = watchdog["host_action"]
        self.assertEqual(self.probe(), ("DESKTOP_SIGNED_IN", "c2"))
        self.assertFalse(action("LOCK_DESKTOP"))
        self.options.add("desktop-lock")
        for field, value in (("User", "65534"), ("Type", "tty"), ("Seat", "seat1"), ("Remote", "yes"),
                             ("Active", "no"), ("State", "closing"), ("LockedHint", "yes"), ("Service", "ssh")):
            with self.subTest(field=field), patch.dict(self.session, {field: value}):
                self.assertFalse(action("LOCK_DESKTOP"))
        self.assertFalse(action("UNLOCK_DESKTOP"))
        self.assertFalse(self.commands)
        self.assertTrue(action("LOCK_DESKTOP"))
        self.assertEqual(self.commands, [("--no-ask-password", "lock-session", "c2")])

    def test_greeter_and_locked_session_are_distinct(self):
        self.active = "c3"
        self.rows = [dict(self.session, Id="c3", Class="greeter", Service="lightdm-greeter", User="111")]
        self.assertEqual(self.probe(), ("DESKTOP_GREETER", None))
        self.rows.append(dict(self.session, State="online", Active="no", LockedHint="yes"))
        self.assertEqual(self.probe(), ("DESKTOP_LOCKED", None))
        self.active = "c4"
        self.assertEqual(self.probe(), ("DESKTOP_UNKNOWN", None))

    def test_unknown_when_logind_unavailable(self):
        with patch.dict(self.probe.__globals__, run=lambda *_: subprocess.CompletedProcess([], 1)):
            self.assertEqual(self.probe(), ("DESKTOP_UNKNOWN", None))


class HostTest(unittest.TestCase):
    def setUp(self):
        self.commands = []
        self.options = {"monitor", "recovery"}
        self.stack = {"database": ("db", True, "healthy"), "backend": ("api", True, "")}
        self.app = ("ok", "42")
        self.state = {}
        self.api = "unreachable"
        self.health = watchdog["host_health"]

        def run(*command):
            self.commands.append(command)
            return subprocess.CompletedProcess(command, 0, stdout="")

        overrides = patch.dict(self.health.__globals__, host_options=lambda: self.options,
                               containers=lambda: self.stack.copy(), desktop_state=lambda: self.app,
                               observe=lambda: dict(ok, api=self.api), run=run,
                               power_allowed=lambda action: True, unit_state=lambda unit: "active")
        overrides.start()
        self.addCleanup(overrides.stop)

    def sample(self, now):
        previous = self.state
        self.state = {"sample": now, "checks": dict(ok, api=self.api)}
        self.health(previous, self.state)

    def test_backend_requires_sustained_failure_and_respects_budget(self):
        for second in range(0, 90, 30):
            self.sample(second)
        self.assertFalse(self.commands)
        self.sample(90)
        self.assertEqual(self.commands[0][-4:], ("restart", "--time", "10", "api"))
        self.sample(180)
        self.assertEqual(len(self.commands), 1)
        self.sample(390)
        self.sample(810)
        self.assertEqual(len(self.commands), 2)

    def test_database_outage_only_notifies_once(self):
        self.stack["database"] = ("db", True, "unhealthy")
        self.sample(0)
        self.sample(120)
        self.assertEqual([cmd[0] for cmd in self.commands], ["/usr/bin/notify-send"])

    def test_never_restart_stopped_backend_or_on_invalid_tls(self):
        self.stack["backend"] = ("api", False, "")
        self.sample(0)
        self.sample(120)
        self.stack["backend"] = ("api", True, "")
        self.api = "tls-error"
        self.sample(180)
        self.sample(300)
        self.assertFalse(self.commands)

    def test_only_matching_idle_process_with_expired_heartbeat_is_stalled(self):
        check = watchdog["desktop_state"]
        pid = os.getpid()
        result = subprocess.CompletedProcess([], 0, stdout=str(pid))
        with tempfile.TemporaryDirectory() as runtime, patch.dict(os.environ, XDG_RUNTIME_DIR=runtime), \
                patch.dict(check.__globals__, run=lambda *_: result), patch("time.monotonic", return_value=200):
            heartbeat = Path(runtime) / f"ultima-host-heartbeat-{pid}"
            self.assertEqual(check()[0], "unknown")
            heartbeat.write_text("0 10 0")
            self.assertEqual(check()[0], "unknown")
            heartbeat.write_text(f"{pid} 195 0")
            self.assertEqual(check()[0], "ok")
            heartbeat.write_text(f"{pid} 100 1")
            self.assertEqual(check()[0], "busy")
            heartbeat.write_text(f"{pid} 100 0")
            self.assertEqual(check(), ("stalled", str(pid)))
            with subprocess.Popen(["/usr/bin/sleep", "0.2"]) as child:
                self.assertEqual(check()[0], "busy")

    def test_only_stalled_idle_desktop_is_restarted(self):
        self.api = "ok"
        for state in ("unknown", "inactive", "busy", "ok"):
            self.app = (state, "42")
            self.sample(10)
        self.assertFalse(self.commands)
        self.app = ("stalled", "42")
        self.sample(120)
        self.sample(150)
        self.assertEqual([cmd[-2:] for cmd in self.commands], [("try-restart", "ultima.service")])

    def test_read_only_and_power_are_separate_opt_ins(self):
        action = watchdog["host_action"]
        self.options = {"monitor"}
        self.sample(0)
        self.sample(120)
        self.assertFalse(action("RESTART_SERVER"))
        self.options.add("controls")
        self.assertFalse(action("POWER_OFF"))
        self.assertFalse(action("anything"))
        self.assertFalse(self.commands)
        self.options.add("power")
        with patch.dict(action.__globals__, power_allowed=lambda action: False):
            self.assertFalse(action("REBOOT"))
        self.assertTrue(action("POWER_OFF"))
        self.assertEqual(self.commands[0][-1], "poweroff")
        self.assertIn("--check-inhibitors=yes", self.commands[0])


if __name__ == "__main__":
    unittest.main()
