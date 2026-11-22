#!/usr/bin/env python3
"""Rehearse a quiesced PostgreSQL+blob restore using disposable fixtures only.

Requires the built :server:installDist distribution and Docker. Uses generated test
credentials, two throwaway databases, temporary blob roots, and loopback ports.
Never reads deployment connection settings, application databases or user files.
"""
import base64
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import socket
import subprocess
import tempfile
import time
import urllib.error
import urllib.request
import uuid

ROOT = Path(__file__).resolve().parents[2]
SERVER = ROOT / "backend/build/install/server/bin/server"
CHUNK = 262144
NAME = "ultima-restore-" + uuid.uuid4().hex
USER = "ultima_restore"
SOURCE_DB = "restore_source"
TARGET_DB = "restore_target"
process = None
log_stream = None
started = False


def docker(*args, **kwargs):
    return subprocess.run(["docker", *args], check=True, **kwargs)


def free_port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


def env_for(database, blobs, port, pg_port, password):
    env = {k: v for k, v in os.environ.items() if not k.startswith("ULTIMA_")}
    env.update(ULTIMA_DATABASE_URL=f"jdbc:postgresql://127.0.0.1:{pg_port}/{database}",
               ULTIMA_DATABASE_USER=USER, ULTIMA_DATABASE_PASSWORD=password,
               ULTIMA_BLOB_DIRECTORY=str(blobs), ULTIMA_HOST="127.0.0.1", ULTIMA_PORT=str(port))
    return env


def api(base, path, token=None, body=None, expected=200):
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = "Bearer " + token
    request = urllib.request.Request(base + path, headers=headers,
                                     data=None if body is None else json.dumps(body).encode())
    try:
        with urllib.request.urlopen(request, timeout=15) as response:
            assert response.status == expected, "Unexpected fixture API status"
            payload = response.read()
            return json.loads(payload) if payload else None
    except urllib.error.HTTPError as failure:
        if failure.code != expected:
            raise AssertionError(f"Fixture API failed: {path} ({failure.code})") from None
        return json.loads(failure.read())


def start(env, directory):
    global process, log_stream
    log_stream = open(directory / ("server-" + env["ULTIMA_PORT"] + ".log"), "wb")
    process = subprocess.Popen([str(SERVER)], env=env, cwd=directory,
                               stdout=log_stream, stderr=subprocess.STDOUT)
    base = "http://127.0.0.1:" + env["ULTIMA_PORT"]
    for _ in range(150):
        if process.poll() is not None:
            raise RuntimeError("Fixture backend exited during startup")
        try:
            api(base, "/health")
            return base
        except (OSError, AssertionError):
            time.sleep(0.2)
    raise RuntimeError("Fixture backend did not become ready")


def stop():
    global process, log_stream
    if process is not None:
        process.terminate()
        try:
            process.wait(timeout=15)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait(timeout=5)
        process = None
    if log_stream is not None:
        log_stream.close()
        log_stream = None


def bootstrap(env, base, label):
    result = subprocess.run([str(SERVER), "bootstrap", label], env=env,
                            capture_output=True, text=True, check=True, timeout=30)
    code = re.search(r"One-use pairing code.*: ([0-9a-f]{64})", result.stdout)
    if not code:
        raise RuntimeError("Could not parse fixture pairing code")
    return api(base, "/v1/pair/join", body={"code": code.group(1),
               "deviceId": str(uuid.uuid4()), "deviceName": label})


def metadata(device, payload, label):
    return {"id": str(uuid.uuid4()), "recipientDeviceId": device,
            "fileName": label, "size": len(payload), "sha256": hashlib.sha256(payload).hexdigest()}


def upload_chunk(base, token, request, payload, offset=0):
    return api(base, "/v1/inbox/files/" + request["id"] + "/chunks", token,
               {"offset": offset, "data": base64.b64encode(payload).decode()})


def assert_logs_are_clean(directory, secrets_used):
    """Real server logs of both runs must not contain credentials, codes or message content."""
    logs = list(directory.glob("server-*.log"))
    assert len(logs) == 2 and all(log.stat().st_size > 0 for log in logs), "Expected two server logs"
    for log in logs:
        content = log.read_text(errors="replace")
        for label, value in secrets_used.items():
            assert value not in content, f"Server log contains {label}"


def manifest(directory):
    return {p.name: hashlib.sha256(p.read_bytes()).hexdigest()
            for p in directory.iterdir() if p.is_file()}


if not SERVER.is_file():
    raise SystemExit("Build first: bash gradlew -PbackendOnly=true :server:installDist --no-daemon")
try:
    password = secrets.token_hex(32)
    container_env = dict(os.environ, POSTGRES_USER=USER, POSTGRES_DB=SOURCE_DB, POSTGRES_PASSWORD=password)
    docker("run", "--rm", "-d", "--name", NAME, "-e", "POSTGRES_USER", "-e", "POSTGRES_DB",
           "-e", "POSTGRES_PASSWORD", "-p", "127.0.0.1::5432", "postgres:17.9",
           env=container_env, stdout=subprocess.DEVNULL)
    started = True
    for _ in range(60):
        result = subprocess.run(["docker", "exec", NAME, "pg_isready", "-h", "127.0.0.1", "-U", USER, "-d", SOURCE_DB],
                                stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        if result.returncode == 0:
            break
        time.sleep(0.2)
    else:
        raise RuntimeError("Disposable PostgreSQL did not start")
    port = subprocess.check_output(["docker", "port", NAME, "5432/tcp"], text=True).strip().rsplit(":", 1)[1]
    docker("exec", NAME, "createdb", "-U", USER, TARGET_DB)
    with tempfile.TemporaryDirectory(prefix="ultima-restore-") as temporary:
        work = Path(temporary)
        source_blobs = work / "source-blobs"
        original_env = env_for(SOURCE_DB, source_blobs, free_port(), port, password)
        base = start(original_env, work)
        owner = bootstrap(original_env, base, "Restore owner")
        recipient = bootstrap(original_env, base, "Restore recipient")
        owner_token, target_token = owner["credential"], recipient["credential"]
        owner_device = owner["identity"]["deviceId"]
        # A second owner device receives text; the other account receives shared files.
        ticket = api(base, "/v1/pair/create", owner_token, {})
        join = {"code": ticket["code"], "deviceId": str(uuid.uuid4()), "deviceName": "Text recipient"}
        api(base, "/v1/pair/join", body=join)
        api(base, "/v1/pair/" + ticket["id"] + "/confirm", owner_token, {}, expected=204)
        paired = api(base, "/v1/pair/join", body=join)
        text_id = str(uuid.uuid4())
        api(base, "/v1/inbox/text", owner_token,
            {"id": text_id, "recipientDeviceId": join["deviceId"], "text": "Restore this fixture text"})
        text_receipt = api(base, "/v1/inbox/text/received", paired["credential"], {"ids": [text_id]})
        payload = bytes(i % 251 for i in range(CHUNK + 123))
        ready = metadata(owner_device, payload, "ready.bin")
        api(base, "/v1/inbox/shares/uploads", owner_token, ready)
        upload_chunk(base, owner_token, ready, payload[:CHUNK])
        upload_chunk(base, owner_token, ready, payload[CHUNK:], CHUNK)
        api(base, "/v1/inbox/files/" + ready["id"] + "/finish", owner_token, {})
        code = api(base, "/v1/inbox/shares/code", target_token, {})
        grant = api(base, "/v1/inbox/shares", owner_token, {"fileId": ready["id"], "code": code["code"]})
        prefix = base64.b64decode(api(base, "/v1/inbox/shares/" + grant["id"] + "/chunks?offset=0&count=100000", target_token)["data"])
        partial = metadata(owner_device, payload, "partial.bin")
        api(base, "/v1/inbox/shares/uploads", owner_token, partial)
        upload_chunk(base, owner_token, partial, payload[:CHUNK])
        ended = metadata(owner_device, b"cancelled", "cancelled.bin")
        api(base, "/v1/inbox/shares/uploads", owner_token, ended)
        api(base, "/v1/inbox/files/" + ended["id"] + "/cancel", owner_token, {})
        revoked_file = metadata(owner_device, b"revoked fixture", "revoked.bin")
        api(base, "/v1/inbox/shares/uploads", owner_token, revoked_file)
        upload_chunk(base, owner_token, revoked_file, b"revoked fixture")
        api(base, "/v1/inbox/files/" + revoked_file["id"] + "/finish", owner_token, {})
        revoked_code = api(base, "/v1/inbox/shares/code", target_token, {})
        revoked_grant = api(base, "/v1/inbox/shares", owner_token, {"fileId": revoked_file["id"], "code": revoked_code["code"]})
        api(base, "/v1/inbox/shares/" + revoked_grant["id"] + "/revoke", owner_token, {})
        # Quiesce all writes before capturing the matching database/blob set.
        stop()
        dump = work / "database.dump"
        with dump.open("wb") as output:
            docker("exec", NAME, "pg_dump", "-U", USER, "-d", SOURCE_DB, "-Fc", stdout=output)
        backup_blobs = work / "backup-blobs"
        shutil.copytree(source_blobs, backup_blobs)
        recorded = manifest(backup_blobs)
        assert any(k.endswith(".part") for k in recorded) and any(k.endswith(".blob") for k in recorded)
        restored_blobs = work / "restored-blobs"
        shutil.copytree(backup_blobs, restored_blobs)
        with dump.open("rb") as backup:
            docker("exec", "-i", NAME, "pg_restore", "-U", USER, "-d", TARGET_DB,
                   "--exit-on-error", stdin=backup, stdout=subprocess.DEVNULL)
        assert manifest(restored_blobs) == recorded
        restored_env = env_for(TARGET_DB, restored_blobs, free_port(), port, password)
        base = start(restored_env, work)
        assert api(base, "/v1/me", owner_token)["accountId"] == owner["identity"]["accountId"]
        assert api(base, "/v1/inbox/text/receipts/query", owner_token, {"ids": [text_id]}) == text_receipt
        assert api(base, "/v1/inbox/text?cursor=0", paired["credential"])["messages"][0]["text"] == "Restore this fixture text"
        api(base, "/v1/inbox/shares/" + revoked_grant["id"] + "/chunks?offset=0&count=1", target_token, expected=410)
        assert api(base, "/v1/inbox/files/" + partial["id"], owner_token)["offset"] == CHUNK
        upload_chunk(base, owner_token, partial, payload[CHUNK:], CHUNK)
        api(base, "/v1/inbox/files/" + partial["id"] + "/finish", owner_token, {})
        tail = base64.b64decode(api(base, "/v1/inbox/shares/" + grant["id"] + "/chunks?offset=100000&count=262144", target_token)["data"])
        assert hashlib.sha256(prefix + tail).hexdigest() == ready["sha256"]
        receipt = api(base, "/v1/inbox/shares/" + grant["id"] + "/saved", target_token, {"sha256": ready["sha256"]})
        assert receipt["savedAt"] > 0
        ready_blob = restored_blobs / next(name for name, digest in recorded.items() if name.endswith(".blob") and digest == ready["sha256"])
        ready_blob.write_bytes(b"")
        api(base, "/v1/inbox/shares/" + grant["id"] + "/chunks?offset=0&count=1", target_token, expected=503)
        assert api(base, "/v1/inbox/files/" + ready["id"], owner_token)["offset"] == len(payload)
        shutil.copy2(backup_blobs / ready_blob.name, ready_blob)
        api(base, "/v1/inbox/shares/" + grant["id"] + "/revoke", owner_token, {})
        api(base, "/v1/inbox/shares/" + grant["id"] + "/chunks?offset=0&count=1", target_token, expected=410)
        assert api(base, "/v1/inbox/shares", owner_token, {"fileId": ready["id"], "code": code["code"]})["state"] == "REVOKED"
        api(base, "/v1/inbox/shares/uploads", owner_token, ended, expected=410)
        # A rejected credential and a failing request must not be echoed either.
        api(base, "/v1/me", "not-a-credential-" + password[:16], expected=401)
        stop()
        assert_logs_are_clean(work, {
            "a device credential": owner_token, "a second device credential": target_token,
            "a paired device credential": paired["credential"], "a pairing code": ticket["code"],
            "a receive code": code["code"], "a revoked receive code": revoked_code["code"],
            "message text": "Restore this fixture text", "the database password": password,
            "a rejected bearer value": "not-a-credential-" + password[:16],
        })
    print("PASS: server logs free of credentials, codes and message text; quiesced database/blob restore; credentials, text receipts, partial upload resume, shared download checksum, grant revoke and terminal retry protection")
finally:
    stop()
    if started:
        subprocess.run(["docker", "stop", "--timeout=1", NAME], check=True, stdout=subprocess.DEVNULL)
