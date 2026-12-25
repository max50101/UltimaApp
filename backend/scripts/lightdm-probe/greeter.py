"""One disposable LightDM authentication conversation per scenario, inside the lab only."""

import os
import pwd
import secrets
from pathlib import Path

import gi

gi.require_version("LightDM", "1")
from gi.repository import GLib, LightDM

USER = "ultima-probe"
LAB = Path("/run/ultima-lab")


class Probe:
    def __init__(self):
        self.loop = GLib.MainLoop()
        self.greeter = LightDM.Greeter()
        self.greeter.connect("show-prompt", self.prompt)
        self.greeter.connect("authentication-complete", self.complete)
        self.scenarios = iter(("cancel", "deny", "login"))
        self.events = (LAB / "events").open("a", encoding="ascii", buffering=1)

    def start(self):
        if not self.greeter.connect_to_daemon_sync():
            raise RuntimeError("Cannot connect to LightDM")
        self.authenticate()
        self.loop.run()

    def authenticate(self):
        self.scenario = next(self.scenarios)
        self.prompted = False
        self.greeter.authenticate(USER)
        return GLib.SOURCE_REMOVE

    def fail(self):
        self.events.write("failed\n")
        self.loop.quit()

    def prompt(self, greeter, _message, kind):
        if self.prompted or kind != LightDM.PromptType.SECRET or greeter.get_authentication_user() != USER:
            self.fail()
            return
        self.prompted = True
        if self.scenario == "cancel":
            # LightDM 1.30 drops the conversation without authentication-complete.
            if not greeter.cancel_authentication() or greeter.get_is_authenticated():
                self.fail()
                return
            self.events.write("cancel\n")
            GLib.idle_add(self.authenticate)
        elif self.scenario == "deny":
            greeter.respond(secrets.token_urlsafe(16))
        else:
            with (LAB / "fixture").open(encoding="ascii") as channel:
                greeter.respond(channel.readline().rstrip("\n"))

    def complete(self, greeter):
        if not self.prompted or greeter.get_is_authenticated() != (self.scenario == "login"):
            self.fail()
            return
        if self.scenario == "cancel":
            self.fail()
        elif self.scenario == "deny":
            self.events.write(self.scenario + "\n")
            GLib.idle_add(self.authenticate)
        elif greeter.get_authentication_user() != USER:
            self.fail()
        else:
            self.events.write("authenticated\n")
            if not greeter.start_session_sync("ultima-test-x11"):
                self.fail()


if __name__ == "__main__":
    if not Path("/.dockerenv").exists() or os.getuid() != pwd.getpwnam("lightdm").pw_uid:
        raise SystemExit("Only run as the lab greeter")
    Probe().start()
