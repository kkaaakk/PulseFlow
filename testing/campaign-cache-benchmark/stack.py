"""Compose lifecycle and measurement helpers shared by all three experiments."""

from datetime import datetime, timezone
import hashlib
from pathlib import Path
import json
import os
import platform
import re
import secrets
import subprocess
import time

import psutil
import pymysql
import redis
import requests


HERE = Path(__file__).resolve().parent
ROOT = HERE.parent.parent
APPS = ("phase-app", "phase-peer")
PORTS = dict(zip(APPS, (28480, 28481)))
KAFKA = "127.0.0.1:29192"
MODES = ("ORIGINAL", "MYSQL_JOIN", "REDIS", "CAFFEINE", "MULTI_LEVEL")
PROFILES = {"hot": ("180s", "180s"), "equal": ("5s", "5s"), "candidate": ("5s", "30s")}


def save(path, value):
    path.write_text(json.dumps(value, indent=2, default=str) + "\n", encoding="utf-8")


def append(path, value):
    with path.open("a", encoding="utf-8") as stream:
        stream.write(json.dumps(value, default=str, separators=(",", ":")) + "\n")


def now_ms():
    return time.time_ns() / 1_000_000


def connect_db():
    return pymysql.connect(host="127.0.0.1", port=24306, user="test", password="test", database="pulseflow_test",
                           autocommit=True, connect_timeout=4, read_timeout=15)


def query(db, sql, args=None):
    with db.cursor() as cursor:
        cursor.execute(sql, args)
        return cursor.fetchall()


def stats_delta(before, after):
    return {k: after[k] - before.get(k, 0) for k in after}


def meters_delta(before, after):
    return {k: v for k, v in stats_delta(before["meters"], after["meters"]).items() if not k.endswith(".value")
            or k.startswith("cache.")}


def calls(meters, prefix):
    return round(sum(value for key, value in meters.items() if key.startswith(prefix) and key.endswith(".count")))


def sql_count(meters):
    return calls(meters, "pulseflow.campaign.config.mysql.queries")


def redis_stats(client):
    stats = {k.removeprefix("cmdstat_"): v["calls"] for k, v in client.info("commandstats").items()}
    server = client.info("stats")
    stats.update(expired_keys=server["expired_keys"], total_commands_processed=server["total_commands_processed"])
    return stats


def resources(states):
    return {"heap_peak_bytes_observed": max(s["heap_used_bytes"] for s in states),
            "hikari_active_peak_observed": max(s["meters"].get("hikaricp.connections.active.value", 0) for s in states),
            "hikari_pending_peak_observed": max(s["meters"].get("hikaricp.connections.pending.value", 0) for s in states),
            "gc_count": states[-1]["gc_count"] - states[0]["gc_count"],
            "gc_ms": states[-1]["gc_ms"] - states[0]["gc_ms"]}


class Stack:
    def __init__(self, args):
        self.args = args
        self.out = args.out.resolve()
        self.out.mkdir(parents=True, exist_ok=False)
        if not re.fullmatch(r"pf-phase(?:24|25)-[a-z0-9-]+", args.project):
            raise ValueError("Use a fresh Compose project beginning with pf-phase24- or pf-phase25-")
        self.docker = ["docker", "--context", args.context]
        self.compose = self.docker + ["compose", "--env-file", str(HERE.parent / "metrics-benchmark/isolated.env.example"),
            "-p", args.project, "-f", str(HERE.parent / "docker-compose.test.yml"), "-f", str(HERE / "compose.yml")]
        self.build = args.build.resolve()
        self.jar = self.build / "app.jar"
        self.token = secrets.token_hex(32)
        self.env = dict(os.environ, COMPOSE_PROFILES="", COMPOSE_DISABLE_ENV_FILE="1",
                        PHASE24_JAR=self.jar.as_posix(), PHASE24_CLASSES=(self.build / "classes").as_posix(),
                        PHASE24_TOKEN=self.token, PHASE24_JAVA_IMAGE=args.image)
        self.redis = redis.Redis(host="127.0.0.1", port=26479, socket_timeout=5)
        self.owns_project = False
        self.services = []

    def command(self, argv, timeout=180):
        result = subprocess.run(argv, env=self.env, cwd=ROOT, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                text=True, encoding="utf-8", errors="replace", timeout=timeout)
        output = result.stdout.replace(self.token, "[experiment token]")
        append(self.out / "commands.jsonl", {"command": argv, "status": result.returncode, "output": output})
        if result.returncode:
            raise RuntimeError(f"{argv[0]} failed ({result.returncode}): {output[-5000:]}")
        return output.strip()

    def start(self):
        label = f"label=com.docker.compose.project={self.args.project}"
        for entity, flags in (("container", "-aq"), ("volume", "-q"), ("network", "-q")):
            if self.command(self.docker + [entity, "ls", flags, "--filter", label]):
                raise RuntimeError(f"The requested project already owns a {entity}")
        self.owns_project = True
        background = self.command(self.docker + ["stats", "--no-stream", "--format", "{{.Name}} {{.CPUPerc}} {{.MemUsage}}"])
        self.command(self.compose + ["up", "-d", "--pull", "never", "--no-build", "--wait", "--wait-timeout", "150",
                                     "mysql", "redis", "kafka"])
        with connect_db() as db:
            mysql = query(db, "SELECT VERSION(), @@transaction_isolation, @@innodb_flush_log_at_trx_commit, @@sync_binlog")[0]
            uuid = query(db, "SELECT @@server_uuid")[0][0]
        inside = self.command(self.compose + ["exec", "-T", "-e", "MYSQL_PWD=test", "mysql", "mysql",
                              "--protocol=TCP", "-h127.0.0.1", "-utest", "-N", "-e", "SELECT @@server_uuid"])
        if inside != uuid:
            raise RuntimeError("Loopback MySQL is not the Compose project's server")
        self.redis_identity()
        save(self.out / "environment.json", {
            "started_utc": datetime.now(timezone.utc).isoformat(), "project": self.args.project,
            "git_head": self.command(["git", "rev-parse", "HEAD"]),
            "business_source_status": self.command(["git", "status", "--short", "--", "pulseflow"]),
            "jar_sha256": hashlib.sha256(self.jar.read_bytes()).hexdigest(),
            "java_harness_sha256": {path.name: hashlib.sha256(path.read_bytes()).hexdigest()
                                    for path in (HERE / "BenchMain.java", HERE / "CampaignRead.java")},
            "host": {"os": platform.platform(), "cpu": self.cpu(), "logical_cpus": psutil.cpu_count(),
                     "physical_cores": psutil.cpu_count(logical=False), "ram_bytes": psutil.virtual_memory().total},
            "docker": self.command(self.docker + ["info", "--format", "{{.ServerVersion}} {{.OperatingSystem}} CPUs={{.NCPU}} bytes={{.MemTotal}} Kernel={{.KernelVersion}}"]),
            "compose": self.command(self.docker + ["compose", "version"]),
            "background_docker_before": background, "mysql": mysql,
            "redis": self.redis.info("server")["redis_version"], "python": platform.python_version(),
            "kafka": self.command(self.compose + ["exec", "-T", "kafka", "/opt/kafka/bin/kafka-topics.sh", "--version"]),
            "containers": self.describe(("mysql", "redis", "kafka")),
        })

    def cpu(self):
        if os.name == "nt":
            import winreg
            with winreg.OpenKey(winreg.HKEY_LOCAL_MACHINE, r"HARDWARE\DESCRIPTION\System\CentralProcessor\0") as key:
                return winreg.QueryValueEx(key, "ProcessorNameString")[0].strip()
        return platform.processor() or platform.machine()

    def describe(self, services):
        ids = self.command(self.compose + ["ps", "-q", *services]).splitlines()
        return self.command(self.docker + ["inspect", "--format", "{{.Name}} {{.Id}} {{.Image}} cpu={{.HostConfig.NanoCpus}} mem={{.HostConfig.Memory}}", *ids]).splitlines()

    def redis_identity(self):
        inside = self.command(self.compose + ["exec", "-T", "redis", "redis-cli", "INFO", "server"])
        run_id = self.redis.info("server")["run_id"]
        if f"run_id:{run_id}" not in inside.splitlines():
            raise RuntimeError("Loopback Redis is not the Compose project's server")

    def switch(self, mode, profile, consumers=False, instances=1):
        if self.services:
            self.command(self.compose + ["logs", "--no-color", *self.services])
            self.command(self.compose + ["rm", "--stop", "--force", *self.services])
        local, remote = PROFILES[profile]
        self.env.update(PHASE24_MODE=mode, PHASE24_LOCAL_TTL=local, PHASE24_REDIS_TTL=remote,
                        PHASE24_CONSUME=str(consumers).lower())
        self.command(self.compose + ["up", "-d", "--pull", "never", "--no-deps", "--force-recreate", "--wait", "redis"])
        self.redis_identity()
        if self.redis.dbsize():
            raise RuntimeError("A new Redis process must begin with an empty database")
        self.services = list(APPS[:instances])
        self.command(self.compose + ["up", "-d", "--pull", "never", "--no-deps", *self.services])
        states = {service: self.ready(service) for service in self.services}
        if any(s["mode"] != mode or s["local_ttl_ms"] != int(local[:-1]) * 1000
               or s["redis_ttl_ms"] != int(remote[:-1]) * 1000
               or s["meters"].get("hikaricp.connections.max.value") != 20 for s in states.values()):
            raise RuntimeError("Startup state does not match the mode, TTL or pool cap")
        append(self.out / "switches.jsonl", {"mode": mode, "profile": profile, "consume": consumers, "states": states,
               "containers": self.describe(("redis", *self.services)),
               "java": self.command(self.compose + ["exec", "-T", self.services[0], "java", "-version"])})

    def api(self, endpoint, *, service=APPS[0], method="GET", timeout=6, **params):
        with requests.Session() as session:
            session.trust_env = False
            response = session.request(method, f"http://127.0.0.1:{PORTS[service]}/phase24/{endpoint}",
                                       params=params, timeout=timeout)
            if not response.ok:
                raise RuntimeError(f"{endpoint}: HTTP {response.status_code}: {response.text[:600]}")
            return response.json() if response.content else None

    def ready(self, service, timeout=100):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            try:
                state = self.api("state", service=service, timeout=2)
                if state["ready"]:
                    return state
            except (requests.RequestException, RuntimeError):
                pass
            time.sleep(0.2)
        raise RuntimeError(f"{service} never became ready")

    def close(self):
        if self.owns_project:
            try:
                self.command(self.compose + ["logs", "--no-color", "--tail", "400"])
            finally:
                self.command(self.compose + ["down", "--timeout", "15", "--volumes"])
