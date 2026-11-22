#!/usr/bin/env python3
"""Run integration tests in a disposable PostgreSQL container, never the application DB."""
import os
from pathlib import Path
import secrets
import subprocess
import time
import sys
import uuid

root = Path(__file__).resolve().parents[2]
name = "ultima-test-" + uuid.uuid4().hex
container_env = os.environ.copy()
container_env.update(POSTGRES_USER="ultima_test", POSTGRES_DB="ultima_test", POSTGRES_PASSWORD=secrets.token_hex(32))
started = False
try:
    subprocess.run(["docker", "run", "--rm", "-d", "--name", name,
                    "-e", "POSTGRES_USER", "-e", "POSTGRES_DB", "-e", "POSTGRES_PASSWORD",
                    "-p", "127.0.0.1::5432", "postgres:17.9"], env=container_env, check=True, stdout=subprocess.DEVNULL)
    started = True
    for attempt in range(60):
        if subprocess.run(["docker", "exec", name, "pg_isready", "-U", "ultima_test", "-d", "ultima_test"],
                          stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL).returncode == 0:
            break
        time.sleep(1)
    else:
        raise RuntimeError("Test PostgreSQL did not become ready")
    port = subprocess.check_output(["docker", "port", name, "5432/tcp"], text=True).strip().rsplit(":", 1)[1]
    test_env = os.environ.copy()
    test_env.update(ULTIMA_TEST_DATABASE_URL=f"jdbc:postgresql://127.0.0.1:{port}/ultima_test",
                    ULTIMA_TEST_DATABASE_USER="ultima_test", ULTIMA_TEST_DATABASE_PASSWORD=container_env["POSTGRES_PASSWORD"])
    tasks = [":server:test", ":server:installDist"]
    mode = ["-PbackendOnly=true"]
    if "--clients" in sys.argv:
        mode = []
        tasks += [":shared:data:jvmTest"]
    result = subprocess.run(["bash", "gradlew"] + mode + tasks + ["--no-daemon"], cwd=root, env=test_env)
    raise SystemExit(result.returncode)
finally:
    if started:
        subprocess.run(["docker", "stop", "--timeout=1", name], check=True, stdout=subprocess.DEVNULL)
