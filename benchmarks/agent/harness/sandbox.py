"""An agent and its evaluator each get a separate disposable container and database."""

from __future__ import annotations

import io
import subprocess
import tarfile
import time
import urllib.request
import uuid
from contextlib import contextmanager

WORK = "/tmp/home/repo"
ENV = {
    "PORT": "8080",
    "ASPNETCORE_URLS": "http://0.0.0.0:8080",
    "ASPNETCORE_HTTP_PORTS": "8080",
    "DATABASE_URL": "postgres://modular_monolith:bench@db:5432/modular_monolith",
    "ConnectionStrings__Database": "Host=db;Port=5432;Database=modular_monolith;Username=modular_monolith;Password=bench",
    "ASPNETCORE_ENVIRONMENT": "Development",
    "APP_ENV": "Development",
    "NODE_ENV": "development",
    "Database__ApplyMigrationsOnStartup": "true",
    "Database__SeedDemoData": "true",
    "Authentication__Mode": "LocalJwt",
    "Jwt__Issuer": "modular-monolith-api",
    "Jwt__Audience": "modular-monolith-web",
    "Jwt__SecretKey": "agent-benchmark-signing-key-0123456789-0123456789-0123456789-0123456789-abcdef",
    "RateLimiting__AuthPermitLimit": "10000",
    "EventBus__Transport": "InMemory",
    "JAVA_TOOL_OPTIONS": "-Duser.home=/tmp/home",
    "MM_ALLOW_PRIMARY_EDITS": "1",
    "CLAUDE_CODE_DISABLE_AUTO_MEMORY": "1",
    "DISABLE_AUTOUPDATER": "1",
    "DISABLE_TELEMETRY": "1",
}


def docker(*args, timeout=120, **kwargs):
    return (
        subprocess.run(["docker", *args], check=True, capture_output=True, timeout=timeout, **kwargs)
        .stdout.decode()
        .strip()
    )


def image_id(tag):
    return docker("image", "inspect", "--format", "{{.Id}}", tag)


class Sandbox:
    def __init__(self):
        self.name = "bench-" + uuid.uuid4().hex
        self.db = self.name + "-db"

    def run(self, command, *, timeout=3600, cwd=".", extra=(), check=False, **kwargs):
        return subprocess.run(
            ["docker", "exec", *extra, "-w", WORK + "/" + cwd, self.name, "bash", "-ec", command],
            timeout=timeout,
            check=check,
            **kwargs,
        )

    def sql(self, statement):
        return docker(
            "exec", self.db, "psql", "-XqAt", "-v", "ON_ERROR_STOP=1", "-U", "modular_monolith", "-c", statement
        )

    def start(self, command):
        self.command = command
        docker("exec", "-d", "-w", WORK, self.name, "bash", "-ec", "exec >>/tmp/app.log 2>&1; " + command)
        port = docker("port", self.name, "8080/tcp").rsplit(":", 1)[1]
        self.url = f"http://127.0.0.1:{port}"
        opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
        for _ in range(90):
            try:
                with opener.open(self.url + "/ready", timeout=2) as response:
                    if response.status == 200:
                        return
            except OSError:
                pass
            time.sleep(1)
        raise RuntimeError("Readiness failed: " + docker("exec", self.name, "tail", "-50", "/tmp/app.log"))

    def shipment_events(self):
        return set(self.sql("SELECT id FROM shipments.outbox_messages").splitlines())

    def replay(self, event_ids):
        # Reuse the original event IDs. Clear only producer dispatch markers, never
        # consumer inbox rows. A synchronous implementation has no messages to replay.
        if not event_ids:
            self.crash()
            self.start(self.command)
            return False
        ids = ",".join("'" + str(uuid.UUID(i)) + "'" for i in event_ids)
        rewind = f"""
            BEGIN;
            DELETE FROM shipments.outbox_message_consumers WHERE outbox_message_id IN ({ids});
            UPDATE shipments.outbox_messages SET processed_on_utc=NULL, error=NULL,
                attempt_count=0, next_attempt_on_utc=NULL WHERE id IN ({ids});
            COMMIT;
        """
        # Pause the inbox claim in a real handler. Interrupt the process while
        # PostgreSQL is waiting, then retry the same delivery on a fresh process.
        blocker = "bench_replay_" + uuid.uuid4().hex
        docker(
            "exec",
            "-d",
            "-e",
            "PGAPPNAME=" + blocker,
            self.db,
            "psql",
            "-U",
            "modular_monolith",
            "-c",
            "BEGIN; LOCK orders.inbox_message_consumers, inventory.inbox_message_consumers "
            "IN ACCESS EXCLUSIVE MODE; SELECT pg_sleep(90); ROLLBACK;",
        )
        active = f"FROM pg_stat_activity WHERE application_name='{blocker}'"
        try:
            self.wait_sql("SELECT count(*) " + active + " AND wait_event='PgSleep'")
            self.sql(rewind)
            interrupted = self.wait_sql(
                "SELECT count(*) FROM pg_stat_activity WHERE wait_event_type='Lock' "
                "AND query ILIKE '%inbox_message_consumers%'",
                required=False,
            )
            self.crash()
        finally:
            self.sql("SELECT pg_cancel_backend(pid) " + active)
        self.sql(rewind)
        self.start(self.command)
        self.wait_sql(
            f"SELECT (count(*)={len(event_ids)})::int FROM shipments.outbox_messages "
            f"WHERE id IN ({ids}) AND processed_on_utc IS NOT NULL AND error IS NULL"
        )

        return interrupted

    def wait_sql(self, query, required=True):
        for _ in range(40):
            if int(self.sql(query)):
                return True
            time.sleep(0.2)
        if required:
            raise RuntimeError("Replay timed out waiting for " + query)
        return False

    def crash(self):
        # Kill the application and all workers without graceful draining. Preserve PostgreSQL.
        docker("restart", "-t", "0", self.name)


@contextmanager
def sandbox(root, image, postgres):
    box = Sandbox()
    docker("network", "create", box.name)
    try:
        docker(
            "run",
            "-d",
            "--name",
            box.db,
            "--network",
            box.name,
            "--network-alias",
            "db",
            "-e",
            "POSTGRES_USER=modular_monolith",
            "-e",
            "POSTGRES_PASSWORD=bench",
            postgres,
        )
        env = [arg for k, v in ENV.items() for arg in ("-e", k + "=" + v)]
        docker(
            "run",
            "-d",
            "--init",
            "--name",
            box.name,
            "--network",
            box.name,
            "--user",
            "1000:1000",
            "--cap-drop=ALL",
            "--security-opt=no-new-privileges",
            "-p",
            "127.0.0.1::8080",
            *env,
            image,
            "sleep",
            "infinity",
        )
        # No host mounts, shared caches, Docker socket, sibling workspaces or harness.
        archive = io.BytesIO()
        with tarfile.open(fileobj=archive, mode="w") as tar:
            tar.add(root, arcname=".")
        docker(
            "exec",
            "-i",
            box.name,
            "bash",
            "-ec",
            f"mkdir -p {WORK}; tar --no-same-owner -xf - -C {WORK}",
            input=archive.getvalue(),
        )
        docker(
            "exec",
            box.db,
            "sh",
            "-ec",
            "for i in $(seq 1 60); do pg_isready -h 127.0.0.1 -U modular_monolith && exit 0; sleep 1; done; exit 1",
        )
        yield box
    finally:
        for args in (("rm", "-fv", box.name, box.db), ("network", "rm", box.name)):
            subprocess.run(["docker", *args], capture_output=True, timeout=90, check=False)
