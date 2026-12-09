"""Run k6 on a disposable Compose project using synthetic requests and quotas."""
import argparse
import base64
from datetime import datetime
import json
import os
from pathlib import Path
import platform
import re
import secrets
import shutil
import socket
import subprocess
import threading
import time
from urllib.request import Request, urlopen
import zipfile

ROOT = Path(__file__).resolve().parents[1]
BENCH = ROOT / "loadtest"
MODEL = "mock-load"
COST = 5
BASELINE_RATE = 20
MOCK_DELAY = 200
STREAM_DELAY = 50
MOCK_CHUNKS = 5


def free_ports(count):
    listeners = [socket.socket() for _ in range(count)]
    try:
        for listener in listeners:
            listener.bind(("127.0.0.1", 0))
        return [listener.getsockname()[1] for listener in listeners]
    finally:
        for listener in listeners:
            listener.close()


def read_json(url, method="GET", data=None, token=None, timeout=4):
    headers = {"Content-Type": "application/json"}
    if token is not None:
        headers["Authorization"] = "Bearer " + token
    body = json.dumps(data).encode() if data is not None else None
    with urlopen(Request(url, body, headers, method=method), timeout=timeout) as response:
        return json.load(response)


def wait_ready(base):
    deadline = time.monotonic() + 45
    while time.monotonic() < deadline:
        try:
            if read_json(base + "/actuator/health").get("status") == "UP":
                return
        except OSError:
            pass
        time.sleep(0.5)
    raise RuntimeError("Service did not become healthy: " + base)


class Bench:
    def __init__(self, args):
        self.args = args
        suffix = secrets.token_hex(4)
        self.directory = ROOT / "work" / ("m8-load-" + suffix)
        self.directory.mkdir(parents=True)
        mysql, redis, gateway, upstream = free_ports(4)
        self.gateway = f"http://127.0.0.1:{gateway}"
        self.upstream = f"http://127.0.0.1:{upstream}"
        self.env = dict(os.environ, MYSQL_PORT=str(mysql), REDIS_PORT=str(redis), GATEWAY_PORT=str(gateway),
                        MOCK_PORT=str(upstream), MOCK_DELAY_MS=str(MOCK_DELAY), MOCK_ERROR_RATE="0",
                        MOCK_STREAM_INTERVAL_MS=str(STREAM_DELAY), MOCK_STREAM_CHUNKS=str(MOCK_CHUNKS),
                        MOCK_OMIT_USAGE="false", NO_PROXY="localhost,127.0.0.1",
                        M7_DEMO_DB_URL=f"jdbc:mysql://127.0.0.1:{mysql}/llm_gateway"
                                       "?allowPublicKeyRetrieval=true&useSSL=false&serverTimezone=UTC",
                        ENCRYPTION_KEY=base64.b64encode(secrets.token_bytes(32)).decode())
        for name in ("MYSQL_ROOT_PASSWORD", "DB_PASSWORD", "JWT_SECRET", "M7_DEMO_PASSWORD", "MOCK_UPSTREAM_API_KEY"):
            self.env[name] = secrets.token_urlsafe(36)
        if self.args.dept_shards is not None:
            self.env["DEPT_SHARDS"] = str(self.args.dept_shards)
        override = self.directory / "compose.yml"
        mysql_override = ""
        if self.args.mysql_flush_log_at_trx_commit is not None:
            mysql_override = (
                "  mysql:\n"
                f"    command: [\"--innodb-flush-log-at-trx-commit={self.args.mysql_flush_log_at_trx_commit}\"]\n"
            )
        gateway_env = ""
        if self.args.dept_shards is not None:
            gateway_env = f"    environment:\n      DEPT_SHARDS: \"{self.args.dept_shards}\"\n"
        override.write_text(
            "services:\n"
            + mysql_override
            + "  gateway:\n    image: llm-gateway-m8:local\n"
            + gateway_env
            + "  mock-upstream:\n    image: llm-gateway-m8-mock:local\n"
            "    environment:\n      - MOCK_UPSTREAM_API_KEY\n", encoding="utf-8")
        self.compose = ["docker", "compose", "-f", "docker-compose.yml", "-f", str(override),
                        "--project-name", "llm-gateway-m8-" + suffix]

    def docker(self, *args, capture=False, stdin=None, check=True, timeout=120):
        return subprocess.run([*self.compose, *args], cwd=ROOT, env=self.env, check=check,
                              capture_output=capture, input=stdin, text=True, timeout=timeout)

    def sql(self, query):
        return self.docker("exec", "-T", "mysql", "sh", "-c",
                           'MYSQL_PWD="$MYSQL_PASSWORD" exec mysql --batch --skip-column-names -u gateway llm_gateway',
                           stdin=query, capture=True).stdout

    def api(self, method, path, data, credential=None):
        return read_json(self.gateway + path, method, data, credential)

    def seed(self):
        libs = self.directory / "lib"
        libs.mkdir()
        gateway_jar = ROOT / "gateway/target/gateway-0.1.0-SNAPSHOT.jar"
        with zipfile.ZipFile(gateway_jar) as boot:
            for name in boot.namelist():
                if name.startswith("BOOT-INF/lib/") and name.endswith(".jar"):
                    (libs / Path(name).name).write_bytes(boot.read(name))
        fixture = ["java", "-cp", str(libs / "*"), "deploy/SeedConsoleDemo.java"]
        seed = subprocess.check_output(fixture, cwd=ROOT, env=self.env, text=True, timeout=25)
        staff_id = int(re.search(r"M7_STAFF_ID=(\d+)", seed)[1])

        def login(role):
            return self.api("POST", "/api/auth/login", {
                "username": "m7-" + role, "password": self.env["M7_DEMO_PASSWORD"],
            })["token"]

        admin = login("admin")
        department = self.api("POST", "/api/admin/departments",
                              {"name": "Load test", "initialQuota": 10_000_000}, admin)
        subprocess.run([*fixture, str(department["id"])], cwd=ROOT, env=self.env, check=True, timeout=25)
        self.api("PATCH", f"/api/dept/users/{staff_id}/quota", {"version": 0, "delta": 10_000_000}, login("lead"))
        self.api("PUT", "/api/admin/prices", {"model": MODEL, "inputPrice": 0, "outputPrice": 1_000_000}, admin)
        self.api("POST", "/api/admin/channels", {
            "name": "Local mock", "type": "mock", "baseUrl": "http://mock-upstream:8081/v1",
            "apiKey": self.env["MOCK_UPSTREAM_API_KEY"], "priority": 100, "weight": 1,
            "abilities": [{"groupName": "default", "model": MODEL}],
        }, admin)
        employee = login("staff")

        def create(name, quota, token=employee):
            return self.api("POST", "/api/tokens", {
                "name": name, "quota": quota, "rpmLimit": 0, "tpmLimit": 0, "models": [MODEL],
            }, token)

        def create_extra_user_key(dept_id, username, key_name, key_quota):
            extra_user_id = int(self.sql(f"""
                INSERT INTO users(username, password_hash, dept_id, role, account_id)
                SELECT '{username}', password_hash, {int(dept_id)}, 1, 0
                  FROM users WHERE username = 'm7-staff';
                SET @uid = LAST_INSERT_ID();
                INSERT INTO quota_accounts(owner_type, owner_id) VALUES (2, @uid);
                UPDATE users SET account_id = LAST_INSERT_ID() WHERE id = @uid;
                SELECT @uid;
                """).strip())
            self.api("PATCH", f"/api/dept/users/{extra_user_id}/quota",
                     {"version": 0, "delta": 10_000_000}, admin)
            extra_token = self.api("POST", "/api/auth/login", {
                "username": username, "password": self.env["M7_DEMO_PASSWORD"],
            })["token"]
            return create(key_name, key_quota, extra_token)["key"]

        throughput_keys = [create("throughput", 10_000_000)["key"]]
        for user_idx in range(2, self.args.users_per_dept + 1):
            throughput_keys.append(create_extra_user_key(
                department["id"], f"m8-d1-u{user_idx}", f"throughput-1-{user_idx}", 10_000_000))

        for index in range(2, self.args.departments + 1):
            extra_dept = self.api("POST", "/api/admin/departments",
                                  {"name": f"Load test {index}", "initialQuota": 10_000_000}, admin)
            for user_idx in range(1, self.args.users_per_dept + 1):
                throughput_keys.append(create_extra_user_key(
                    extra_dept["id"], f"m8-d{index}-u{user_idx}", f"throughput-{index}-{user_idx}", 10_000_000))

        tight_dept = None
        if self.args.dept_quota_stage:
            dept_row = self.api("POST", "/api/admin/departments",
                                {"name": "Load test dept-boundary", "initialQuota": 250}, admin)
            dept_keys = [
                create_extra_user_key(dept_row["id"], f"m8-tightdept-u{u}", f"tight-dept-{u}", 10_000_000)
                for u in range(1, self.args.users_per_dept + 1)
            ]
            tight_dept = {"id": dept_row["id"], "key": ",".join(dept_keys)}

        self.primary_dept_id = department["id"]
        result_tuple = {"key": ",".join(throughput_keys)}, create("quota-boundary", 250), tight_dept
        shutil.rmtree(libs, ignore_errors=True)
        return result_tuple

    def stage(self, name, base, key, mode, rate=0, vus=0, duration=0):
        if mode == "rate":
            vus = min(1024, max(50, 2 * rate))
        path = self.directory / (name + ".json")
        environment = dict(os.environ, LOAD_CASE=mode, LOAD_RATE=str(rate), LOAD_VUS=str(vus),
                           LOAD_DURATION=str(duration), LOAD_BASE_URL=base, LOAD_REQUEST_KEY=key,
                           NO_PROXY=self.env["NO_PROXY"], LOAD_SUMMARY=str(path))
        stopping = threading.Event()
        active = []
        observer = None
        if mode == "stream":
            observer = threading.Thread(target=self.sample_streams, args=(stopping, active), daemon=True)
            observer.start()
        try:
            with (self.directory / (name + ".log")).open("wb") as log:
                subprocess.run([str(self.args.k6), "run", "--quiet", "--no-usage-report", str(BENCH / "gateway.js")],
                               cwd=ROOT, env=environment, stdout=log, stderr=subprocess.STDOUT,
                               check=True, timeout=duration + 65)
        finally:
            stopping.set()
            if observer is not None:
                observer.join(timeout=3)
        result = json.loads(path.read_text(encoding="utf-8"))
        result.update(name=name, targetRate=rate, configuredVus=vus, durationSeconds=duration,
                      observedMockStreams=max(active, default=0), streamSamples=len(active))
        result["completedPerSecond"] = round(result["successful"] / (result["durationMs"] / 1000), 2)
        expected = rate * duration if mode == "rate" else 100 if mode in ("quota", "dept_quota") else result["requests"]
        # k6 can start one iteration on the last arrival boundary.
        tolerance = 1 if mode == "rate" else 0
        result["scheduledRequests"] = expected
        result["passed"] = (result["httpFailureRate"] == 0 and result["droppedIterations"] == 0
                            and abs(result["requests"] - expected) <= tolerance and expected > 0
                            and result["successful"] + result["quotaRejected"] == result["requests"]
                            and (mode != "stream" or result["observedMockStreams"] > 0))
        print(f"{name}: {result['successful']}/{result['requests']} successful, target={expected}, "
              f"dropped={result['droppedIterations']}, passed={result['passed']}", flush=True)
        return result

    def sample_streams(self, stopping, observed):
        while not stopping.is_set():
            try:
                health = read_json(self.upstream + "/actuator/health", timeout=2)
                observed.append(int(health["components"]["streams"]["details"]["active"]))
            except (OSError, KeyError):
                pass
            stopping.wait(0.1)

    def shutdown_and_audit(self, tight_id, tight_dept_id=None):
        self.docker("stop", "gateway", timeout=80)
        gateway_log = self.docker("logs", "--no-color", "gateway", capture=True).stdout
        (self.directory / "gateway.log").write_text(gateway_log, encoding="utf-8")
        stopped = re.search(r"written=(\d+) droppedFull=(\d+) droppedClosed=(\d+) droppedWrite=(\d+) unflushed=(\d+)",
                            gateway_log)
        if stopped is None:
            raise RuntimeError("Gateway log writer did not report graceful shutdown")
        shard_summary = re.search(r"Charge shard summary; fastPath=(\d+) slowPathAttempts=(\d+) slowPathRebalances=(\d+)",
                                  gateway_log)
        audit = {name: int(value) for name, value in
                 (line.split("\t") for line in self.sql((BENCH / "audit.sql").read_text()).splitlines())}
        audit["verifiedDeptShards"] = int(self.sql(f"""
            SELECT COUNT(*) FROM quota_accounts WHERE owner_type = 1 AND owner_id = {int(self.primary_dept_id)};
            """).strip())
        p_rem, p_reb = map(int, self.sql(f"""
            SELECT COALESCE(SUM(a.quota), 0),
                (SELECT COUNT(*) FROM quota_ledger ql JOIN quota_accounts qa ON qa.id = ql.account_id
                  WHERE qa.owner_type = 1 AND qa.owner_id = {int(self.primary_dept_id)} AND ql.type = 'REBALANCE')
            FROM quota_accounts a WHERE a.owner_type = 1 AND a.owner_id = {int(self.primary_dept_id)};
            """).split())
        audit["primaryDepartment"] = {"remaining": p_rem, "rebalanceLedgerRows": p_reb}
        if shard_summary is not None:
            fast_path, slow_attempts, slow_rebalances = map(int, shard_summary.groups())
            total_attempts = fast_path + slow_attempts
            audit["chargeShards"] = {
                "fastPath": fast_path,
                "slowPathAttempts": slow_attempts,
                "slowPathRebalances": slow_rebalances,
                "slowPathRatio": round(slow_attempts / total_attempts, 6) if total_attempts > 0 else 0.0,
            }
        audit["mysqlRowLocks"] = {name: int(value) for name, value in (line.split("\t") for line in self.sql("""
            SHOW GLOBAL STATUS WHERE Variable_name IN
              ('Innodb_row_lock_time','Innodb_row_lock_time_max','Innodb_row_lock_waits');
            """).splitlines())}
        audit["mysqlDurability"] = {name: value for name, value in (line.split("\t") for line in self.sql("""
            SHOW GLOBAL VARIABLES WHERE Variable_name IN
              ('innodb_flush_log_at_trx_commit','sync_binlog','log_bin');
            """).splitlines())}
        check_tight = self.sql(f"""
            SELECT a.quota, a.used_quota,
                (SELECT COUNT(*) FROM billing_records b WHERE b.token_id = t.id AND b.status = 2),
                (SELECT COUNT(*) FROM request_logs l WHERE l.token_id = t.id AND l.status_code = 402)
            FROM tokens t JOIN quota_accounts a ON a.id = t.account_id WHERE t.id = {int(tight_id)};
            """)
        quota, used, bills, rejections = map(int, check_tight.split())
        audit.update(tight_key_remaining=quota, tight_key_used=used, tight_key_bills=bills,
                     tight_key_rejections_logged=rejections,
                     writer=dict(zip(("written", "droppedFull", "droppedClosed", "droppedWrite", "unflushed"),
                                     map(int, stopped.groups()))))
        if tight_dept_id is not None:
            check_dept = self.sql(f"""
                SELECT COALESCE(SUM(a.quota), 0), COALESCE(SUM(a.used_quota), 0),
                    (SELECT COUNT(*) FROM billing_records b WHERE b.dept_id = {int(tight_dept_id)} AND b.status = 2),
                    (SELECT COUNT(*) FROM request_logs l JOIN users u ON u.id = l.user_id
                      WHERE u.dept_id = {int(tight_dept_id)} AND l.status_code = 402),
                    (SELECT COUNT(*) FROM quota_ledger ql JOIN quota_accounts qa ON qa.id = ql.account_id
                      WHERE qa.owner_type = 1 AND qa.owner_id = {int(tight_dept_id)} AND ql.type = 'REBALANCE')
                FROM quota_accounts a WHERE a.owner_type = 1 AND a.owner_id = {int(tight_dept_id)};
                """)
            d_rem, d_used, d_bills, d_rej, d_reb_rows = map(int, check_dept.split())
            audit["tightDepartment"] = {
                "remaining": d_rem,
                "used": d_used,
                "bills": d_bills,
                "rejectionsLogged": d_rej,
                "rebalanceLedgerRows": d_reb_rows,
            }
        return audit

    def run(self):
        if not self.args.skip_build:
            self.docker("build", "gateway", "mock-upstream", timeout=240)
        self.docker("up", "-d", "--no-build", "gateway", "mock-upstream")
        wait_ready(self.gateway)
        wait_ready(self.upstream)
        throughput, quota, tight_dept = self.seed()
        key = throughput["key"]

        stages = [
            self.stage("warm-mock", self.upstream, self.env["MOCK_UPSTREAM_API_KEY"], "rate", rate=20, duration=5),
            self.stage("warm-gateway", self.gateway, key, "rate", rate=15, duration=max(12, self.args.seconds)),
        ]
        baseline = self.stage("direct", self.upstream, self.env["MOCK_UPSTREAM_API_KEY"], "rate",
                              rate=BASELINE_RATE, duration=self.args.seconds)
        relay = self.stage("gateway", self.gateway, key, "rate", rate=BASELINE_RATE, duration=self.args.seconds)
        stages.extend((baseline, relay))
        for rate in self.args.rates:
            stage = self.stage(f"rate-{rate}", self.gateway, key, "rate", rate=rate, duration=self.args.seconds)
            stages.append(stage)
            if not stage["passed"]:
                break
        for vus in self.args.stream_vus:
            stage = self.stage(f"stream-{vus}", self.gateway, key, "stream", vus=vus, duration=self.args.seconds)
            stages.append(stage)
            if not stage["passed"]:
                break
        tight = self.stage("quota", self.gateway, quota["key"], "quota", vus=100)
        stages.append(tight)
        dept_tight_ok = True
        if tight_dept is not None:
            dept_tight = self.stage("dept-quota", self.gateway, tight_dept["key"], "dept_quota", vus=100)
            stages.append(dept_tight)
            dept_tight_ok = dept_tight["passed"] and dept_tight["successful"] == 50
        audit = self.shutdown_and_audit(quota["token"]["id"], None if tight_dept is None else tight_dept["id"])
        expected_bills = sum(stage["successful"] for stage in stages if stage["name"] not in ("direct", "warm-mock"))
        audit["expected_bills_from_http"] = expected_bills
        no_diffs = ("pending_bills", "refunded_bills", "wrong_bill_costs", "insufficient_mock_reservations",
                    "settlement_bill_mismatches", "orphan_request_entries", "negative_account_balances",
                    "negative_intermediate_balances", "nonzero_frozen_accounts", "account_ledger_mismatches",
                    "dept_user_settle_mismatches",
                    "success_logs_without_matching_bill", "duplicate_request_logs", "settled_bills_without_logs")
        dept_audit_ok = (tight_dept is None or (
            audit["tightDepartment"]["remaining"] == 0
            and audit["tightDepartment"]["used"] == 250
            and audit["tightDepartment"]["bills"] == 50
            and audit["tightDepartment"]["rejectionsLogged"] == 50
        ))
        audit["passed"] = (all(audit[name] == 0 for name in no_diffs)
                           and audit["settled_bills"] == expected_bills
                           and audit["settled_cost_micro"] == expected_bills * COST
                           and audit["tight_key_remaining"] == 0 and audit["tight_key_used"] == 250
                           and audit["tight_key_bills"] == audit["tight_key_rejections_logged"] == 50
                           and dept_audit_ok
                           and audit["writer"]["written"] == audit["request_logs"]
                           and all(audit["writer"][name] == 0 for name in
                                   ("droppedFull", "droppedClosed", "droppedWrite", "unflushed")))
        result = {
            "recordedAt": datetime.now().astimezone().isoformat(timespec="seconds"),
            "environment": {
                "host": platform.platform(), "logicalCpu": os.cpu_count(),
                "docker": subprocess.check_output(
                    ["docker", "info", "--format", "{{.ServerVersion}}/{{.NCPU}} CPUs/{{.MemTotal}} bytes"],
                    text=True, timeout=12).strip(),
                "commit": subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT, text=True).strip(),
                "k6": subprocess.check_output([str(self.args.k6), "version"], text=True, timeout=10).strip(),
            },
            "workload": {"mockDelayMs": MOCK_DELAY, "mockChunkIntervalMs": STREAM_DELAY, "mockChunks": MOCK_CHUNKS,
                         "secondsPerSample": self.args.seconds, "rates": self.args.rates,
                         "streamVus": self.args.stream_vus, "costMicro": COST,
                         "departmentCount": self.args.departments,
                         "usersPerDepartment": self.args.users_per_dept,
                         "deptShards": audit["verifiedDeptShards"]},
            "latencyDeltaMs": {p: round(relay["latencyMs"][p] - baseline["latencyMs"][p], 3)
                               for p in ("med", "p(99)")},
            "stages": stages,
            "audit": audit,
        }
        self.args.output.parent.mkdir(parents=True, exist_ok=True)
        self.args.output.write_text(json.dumps(result, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
        print("M8_RESULTS", self.args.output, flush=True)
        return (baseline["passed"] and relay["passed"] and tight["passed"] and tight["successful"] == 50
                and dept_tight_ok and audit["passed"])


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--k6", required=True, type=lambda value: Path(value).resolve(strict=True))
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--seconds", type=int, default=20)
    parser.add_argument("--departments", type=int, default=1)
    parser.add_argument("--users-per-dept", type=int, default=1)
    parser.add_argument("--dept-shards", type=int, default=None)
    parser.add_argument("--dept-quota-stage", action="store_true")
    parser.add_argument("--mysql-flush-log-at-trx-commit", type=int, choices=[0, 1, 2], default=None)
    parser.add_argument("--rates", nargs="+", type=int, default=[10, 20, 30, 40, 60, 80, 120, 160, 240, 320, 480, 640, 800])
    parser.add_argument("--stream-vus", nargs="+", type=int, default=[16, 32, 64, 128, 256, 512])
    parser.add_argument("--skip-build", action="store_true")
    args = parser.parse_args()
    if min(args.seconds, args.departments, args.users_per_dept, *args.rates, *args.stream_vus) <= 0:
        parser.error("Run duration, departments, users-per-dept, rates and VUs must be positive")
    if args.dept_shards is not None and args.dept_shards <= 0:
        parser.error("dept-shards must be positive")
    bench = Bench(args)
    print("M8_RUN", bench.directory, flush=True)
    try:
        return 0 if bench.run() else 1
    except Exception:
        logs = bench.docker("logs", "--no-color", "gateway", "mock-upstream", capture=True, check=False)
        (bench.directory / "services.log").write_text(logs.stdout, encoding="utf-8")
        raise
    finally:
        bench.docker("down", "--volumes", check=False, timeout=90)


if __name__ == "__main__":
    raise SystemExit(main())
