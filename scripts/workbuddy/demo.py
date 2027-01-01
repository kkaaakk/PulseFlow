"""Compose and credentials for a local, isolated Windows demo. No Agent or WorkBuddy setup."""

import argparse
import hashlib
import json
import os
import secrets
import shutil
import socket
import subprocess
import time
from pathlib import Path

import httpx

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent.parent


def directory(test):
    return ROOT / "runtime" / ("workbuddy-test" if test else "workbuddy-demo")


def api_port(test):
    return 18403 if test else 18303


def compose(test, *args, sql=None, capture=False):
    folder = directory(test)
    identity = hashlib.sha256(str(folder).casefold().encode()).hexdigest()[:12]
    # The parent compose requires a value even for inactive profiles. Our overlay
    # clears it on Java and we only ever start the five named services.
    env = dict(
        os.environ,
        PULSEFLOW_AGENT_INTERNAL_TOKEN="disabled",
        COMPOSE_PROFILES="",
        WB_DIR=folder.name,
        WB_API_PORT=str(api_port(test)),
        WB_WEB_PORT=str(api_port(test) + 1),
        WB_BUILD=str((folder / "pulseflow.jar").stat().st_mtime_ns),
    )
    command = [
        "docker",
        "compose",
        "--env-file",
        str(folder / "compose.env"),
        "-p",
        f"pulseflow-{folder.name}-{identity}",
        "-f",
        str(ROOT / "testing/docker-compose.test.yml"),
        "-f",
        str(HERE / "compose.yml"),
        *args,
    ]
    result = subprocess.run(
        command,
        cwd=ROOT,
        env=env,
        check=False,
        input=sql,
        stdout=subprocess.PIPE if capture else None,
        timeout=420,
        # The mysql CLI can echo SQL on failure, including the bootstrap digest.
        stderr=subprocess.PIPE if sql is not None else None,
    )
    if result.returncode:
        raise SystemExit(
            f"Docker Compose {args[0]} failed (exit {result.returncode}). See compose.log."
        )
    return result.stdout


def prepare(test):
    folder = directory(test)
    accounts_file = folder / "accounts.json"
    if not accounts_file.exists():
        accounts_file.write_text(
            json.dumps(
                {
                    "operator": {"id": 1024, "password": secrets.token_hex(16)},
                    "admin": {"id": 1, "password": secrets.token_hex(16)},
                },
                indent=2,
            ),
            encoding="utf-8",
        )
    accounts = json.loads(accounts_file.read_text(encoding="utf-8"))
    settings = [
        f"PULSEFLOW_{role.upper()}_PASSWORD={entry['password']}" for role, entry in accounts.items()
    ]
    (folder / "java.env").write_text("\n".join(settings) + "\n", encoding="ascii")
    (folder / "compose.env").touch()  # Avoid reading any user .env file.
    jar = ROOT / "pulseflow/pulseflow-boot/target/pulseflow-boot-1.0.0-SNAPSHOT.jar"
    target = folder / "pulseflow.jar"
    if not target.exists() or jar.stat().st_mtime_ns != target.stat().st_mtime_ns:
        # Never truncate the jar underneath a running JVM during a rebuild.
        staged = target.with_suffix(".new")
        shutil.copy2(jar, staged)
        try:
            staged.replace(target)
        except PermissionError:
            # Docker Desktop may lock the bind-mounted jar on Windows. Only stop
            # the Java service in this exact project, and only when upgrading.
            if not target.exists() or not compose(test, "ps", "-q", "java", capture=True).strip():
                raise
            compose(test, "stop", "java")
            staged.replace(target)


def ready(test, timeout):
    deadline = time.monotonic() + timeout
    base = f"http://127.0.0.1:{api_port(test) + 1}"
    with httpx.Client(timeout=4, trust_env=False) as client:
        while True:
            try:
                if (
                    'id="app"' in client.get(base + "/campaigns").text
                    and client.get(base + "/api/auth/me").json()["code"] == 401
                ):
                    return
            except (httpx.HTTPError, ValueError, KeyError, TypeError):
                pass
            if time.monotonic() >= deadline:
                raise SystemExit("Web/API unavailable. Inspect compose.log and Docker Desktop.")
            time.sleep(2)


SERVICES = ["web", "java", "mysql", "redis", "kafka"]


def start(test):
    prepare(test)
    compose(test, "config", "--quiet")
    for offset, service in enumerate(("java", "web")):
        if not compose(test, "ps", "--status", "running", "-q", service, capture=True).strip():
            port = api_port(test) + offset
            try:
                with socket.socket() as sock:
                    sock.bind(("127.0.0.1", port))
            except OSError:
                raise SystemExit(f"Port {port} unavailable. Free it for {service}.") from None
    compose(test, "up", "-d", "--wait", "--wait-timeout", "180", *SERVICES)
    ready(test, 120)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("action", choices=("start", "stop", "check"))
    parser.add_argument("--test", action="store_true")
    args = parser.parse_args()
    if args.action == "stop":
        if (directory(args.test) / "pulseflow.jar").exists():
            compose(args.test, "stop", *SERVICES)
    else:
        try:
            if args.action == "start":
                start(args.test)
            else:
                running = compose(
                    args.test, "ps", "--status", "running", "--services", capture=True
                )
                missing = set(SERVICES) - set(running.decode().splitlines())
                if missing:
                    raise SystemExit("Services offline: " + ", ".join(sorted(missing)))
                ready(args.test, 8)
        finally:
            if (directory(args.test) / "pulseflow.jar").exists():
                (directory(args.test) / "compose.log").write_bytes(
                    compose(
                        args.test,
                        "logs",
                        "--no-color",
                        "--tail=150",
                        *SERVICES,
                        capture=True,
                    )
                )
