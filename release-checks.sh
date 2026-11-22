#!/usr/bin/env bash
# Runs every automated regression and security check of the release checklist.
#   ./release-checks.sh            all checks
#   ./release-checks.sh clients    desktop and shared client suites
#   ./release-checks.sh backend    server, storage, sync and restore suites
# Needs Java 21, Python 3 and, for "backend", Docker. Uses disposable databases only.
# The inventory of what each suite proves is in docs/implementation/M6D-B3.md.
set -euo pipefail
cd "$(dirname "$0")"
scope="${1:-all}"
case "$scope" in all | clients | backend) ;; *) echo "Usage: $0 [all|clients|backend]" >&2; exit 2 ;; esac

if [ "$scope" != backend ]; then
  tasks=(:shared:domain:jvmTest :shared:protocol:jvmTest :shared:presentation:jvmTest :shared:ui:jvmTest
    :platform:desktop:test :apps:desktop:jvmTest :apps:desktop:jvmJar)
  # UI tests need a display; CI and headless hosts get a virtual one.
  if [ -n "${DISPLAY:-}" ]; then
    ./gradlew "${tasks[@]}" --no-daemon
  else
    xvfb-run -a ./gradlew "${tasks[@]}" --no-daemon
  fi
fi

if [ "$scope" != clients ]; then
  python3 backend/scripts/test-postgres.py --clients
  python3 backend/scripts/test-restore.py
  # The server and storage suites skip themselves without a database. A skipped security test
  # must fail this command instead of passing silently.
  python3 - <<'PY'
import glob
import sys
import xml.etree.ElementTree as xml

for suite in ("backend/build/test-results/test", "kmp/shared/data/build/test-results/jvmTest"):
    tests = skipped = 0
    for report in glob.glob(suite + "/*.xml"):
        root = xml.parse(report).getroot()
        tests += int(root.get("tests"))
        skipped += int(root.get("skipped"))
    print(f"{suite}: {tests} tests, {skipped} skipped")
    if tests == 0 or skipped:
        sys.exit(f"FAIL: {suite} ran no tests or skipped some")
PY
fi
echo "PASS: release checks ($scope)"
