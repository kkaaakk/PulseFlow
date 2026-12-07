"""Provision and operate dedicated Docker stacks for experiments 01–04."""

import argparse
from datetime import datetime
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import threading
import time

import pymysql
import requests

from ingress import BASE, CHINA, record, resources, save
from seed import SCALES, seed

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent.parent


class Suite:
    def __init__(self, args):
        self.args = args
        self.out = args.out.resolve()
        self.out.mkdir(parents=True, exist_ok=True)
        self.docker = ["docker", "--context", args.context]
        self.compose = self.docker + ["compose", "--env-file", str(HERE / "isolated.env.example"),
            "-p", args.project, "-f", str(ROOT / "testing/docker-compose.test.yml"), "-f", str(HERE / "compose.yml")]
        self.env = dict(os.environ)
        self.owns_project = False
        self.env.update({
            "COMPOSE_DISABLE_ENV_FILE": "1", "COMPOSE_PROFILES": "",
            "PULSEFLOW_BENCH_IMAGE": args.image, "PULSEFLOW_BENCH_JAR": str(args.jar.resolve()),
            "PULSEFLOW_BENCH_CLASSES": str(args.harness.resolve()),
            "DOCKER_CONTEXT": args.context,
        })
        if not re.fullmatch(r"pf-metrics-[a-z0-9-]+", args.project):
            raise ValueError("Use a dedicated project name beginning with pf-metrics-")

    def command(self, cmd, capture=False, check=True):
        return subprocess.run(cmd, cwd=ROOT, env=self.env, check=check,
                              stdout=subprocess.PIPE if capture else None, text=True, encoding="utf-8",
                              errors="replace")

    def docker_exec(self, service, *cmd, capture=False):
        name = f"{self.args.project}-{service}-1"
        return self.command(self.docker + ["exec", name, *cmd], capture=capture)

    def start(self, app=False):
        project_filter = f"label=com.docker.compose.project={self.args.project}"
        for entity in ("container", "volume"):
            flags = "-aq" if entity == "container" else "-q"
            existing = self.command(self.docker + [entity, "ls", flags, "--filter", project_filter], capture=True)
            if existing.stdout.strip():
                raise RuntimeError(f"Use a fresh Compose project. Existing {entity} for {self.args.project}")
        self.owns_project = True
        self.command(self.compose + ["up", "-d", "--pull", "never", "--no-build", "--wait",
                                     "--wait-timeout", "160", "mysql", "redis", "kafka"])
        self.command(self.docker + ["exec", "-e", "MYSQL_PWD=test-root", f"{self.args.project}-mysql-1",
                                    "mysql", "-uroot", "-e", "GRANT SELECT ON performance_schema.* TO 'test'@'%';"])
        if not app:
            self.command(self.docker + ["exec", "-e", "MYSQL_PWD=test-root", f"{self.args.project}-mysql-1",
                "mysql", "-uroot", "-e", "UPDATE performance_schema.setup_consumers SET ENABLED='YES' "
                "WHERE NAME='events_statements_cpu';"])
        if app:
            self.command(self.compose + ["up", "-d", "--pull", "never", "--no-build", "--no-deps", "java"])
            with requests.Session() as http:
                http.trust_env = False
                deadline = time.monotonic() + 120
                while time.monotonic() < deadline:
                    try:
                        if http.get(BASE + "/actuator/health", timeout=2).json().get("status") == "UP":
                            break
                    except (requests.RequestException, ValueError):
                        pass
                    time.sleep(0.5)
                else:
                    self.command(self.compose + ["logs", "--no-color", "--tail", "160", "java"])
                    raise RuntimeError("App health never reached UP")
        inspect = []
        for service in ("mysql", "redis", "kafka", "java") if app else ("mysql", "redis", "kafka"):
            named = f"{self.args.project}-{service}-1"
            info = self.command(self.docker + ["inspect", "--format",
                "{{.Name}} {{.Image}} cpu={{.HostConfig.NanoCpus}} mem={{.HostConfig.Memory}}", named], capture=True)
            inspect.append(info.stdout.strip())
        jar_hash = hashlib.sha256(self.args.jar.read_bytes()).hexdigest()
        mounted = None
        if app:
            mounted = self.docker_exec("java", "sha256sum", "/bench/app.jar", capture=True).stdout.split()[0]
            if jar_hash != mounted:
                raise RuntimeError("The running jar does not match the selected host snapshot")
        save(self.out / "stack.json", {"project": self.args.project, "commit": self.args.commit,
            "host_jar_sha256": jar_hash, "container_jar_sha256": mounted, "containers": inspect})

    def down(self):
        self.command(self.compose + ["down", "--timeout", "15"])

    def run_java(self, name, *args):
        print("Starting JVM phase " + name, flush=True)
        command = self.compose + ["run", "--rm", "--no-deps", "-T", "--name",
            f"{self.args.project}-java-1", "--entrypoint", "java", "java", "-Xms256m", "-Xmx768m",
            "-Duser.timezone=Asia/Shanghai", "-Dloader.path=/bench/harness", "-Dloader.main=benchmark.Bench",
            "-cp", "/bench/app.jar", "org.springframework.boot.loader.launch.PropertiesLauncher", *args]
        raw = self.out / f"{name}.log"
        events = self.out / f"{name}.jsonl"
        with raw.open("x", encoding="utf-8") as log, subprocess.Popen(
                command, cwd=ROOT, env=self.env, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                stderr=subprocess.STDOUT, text=True, encoding="utf-8", errors="replace", bufsize=1) as proc:
            for line in proc.stdout:
                log.write(line)
                log.flush()
                if not line.startswith("BENCH "):
                    continue
                event = json.loads(line.removeprefix("BENCH "))
                record(events, **event)
                kind = event["event"]
                if kind in ("init", "window_verify", "aggregate_compare", "reliability", "concurrent_refresh"):
                    print(json.dumps({key: value for key, value in event.items() if key != "sync_ms_by_page"}), flush=True)
                if kind == "redis_control":
                    action = event["action"]
                    if action not in ("stop", "start"):
                        raise RuntimeError("Unknown Redis control operation")
                    start = time.monotonic()
                    result = self.command(self.compose + [action, "redis"], check=False)
                    proc.stdin.write("ok\n" if result.returncode == 0 else "failed\n")
                    proc.stdin.flush()
                    record(events, event="redis_control_complete", action=action, ms=1000*(time.monotonic()-start),
                           returncode=result.returncode, epoch_ms=int(time.time()*1000))
            result = proc.wait()
        if result:
            print(raw.read_text(encoding="utf-8")[-5000:], flush=True)
            raise subprocess.CalledProcessError(result, command)

    def process(self):
        if self.args.mode == "stop":
            self.down()
            return
        try:
            self.start(app=self.args.mode == "ingress")
            if self.args.mode == "ingress":
                self.command([sys.executable, "-u", str(HERE / "ingress.py"), "--project", self.args.project,
                    "--out", str(self.out / "runs"), "--iterations", str(self.args.iterations),
                    "--vus", *map(str, self.args.vus)])
            else:
                self.harness_runs()
        finally:
            if self.owns_project:
                self.down()

    def harness_runs(self):
        stop = threading.Event()
        abort = []
        observer = threading.Thread(target=resources,
            args=(self.args.project, self.out, stop, abort, ("mysql", "redis", "kafka")), daemon=True)
        observer.start()
        try:
            self.run_java("init", "init")
            if self.args.mode == "reliability":
                self.run_java("reliability", "reliability")
                return
            anchor = datetime.now(CHINA).date()
            issues = {}
            for size in SCALES:
                try:
                    if abort or (size == 50000 and shutil.disk_usage(self.out).free < 6 * 1024**3):
                        issues[str(size)] = {"status": "NOT_RUN", "reason": abort or "Less than 6 GiB free before 5M ingest"}
                        break
                    seed(size, anchor, self.out / f"fixture-{size}.json", self.out)
                except (RuntimeError, OSError, pymysql.MySQLError) as exc:
                    issues[str(size)] = {"status": "FAIL", "reason": str(exc)}
                    break
                try:
                    self.run_java(f"aggregate-{size}", "aggregate", str(size), anchor.isoformat())
                except subprocess.CalledProcessError as exc:
                    issues[f"aggregate-{size}"] = {"status": "FAIL", "reason": str(exc)}
                if size == 10_000:
                    try:
                        self.run_java("cache", "cache")
                    except subprocess.CalledProcessError as exc:
                        issues["cache"] = {"status": "FAIL", "reason": str(exc)}
            save(self.out / "scope.json", issues)
            if any(issue["status"] == "FAIL" for issue in issues.values()):
                raise RuntimeError("Benchmark phase failed. See scope.json and the retained logs.")
        finally:
            stop.set()
            observer.join(timeout=12)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode", choices=("ingress", "metrics", "reliability", "stop"))
    parser.add_argument("--project", required=True)
    parser.add_argument("--commit", required=True)
    parser.add_argument("--jar", required=True, type=Path)
    parser.add_argument("--harness", required=True, type=Path)
    parser.add_argument("--out", required=True, type=Path)
    parser.add_argument("--image", default="eclipse-temurin:17-jre-jammy")
    parser.add_argument("--context", default="desktop-linux")
    parser.add_argument("--iterations", default=160, type=int)
    parser.add_argument("--vus", default=[20, 50, 100, 200], type=int, nargs="+", choices=(20, 50, 100, 200))
    Suite(parser.parse_args()).process()


if __name__ == "__main__":
    main()
