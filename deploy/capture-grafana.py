"""Start isolated Compose observability stack, drive k6 traffic, and screenshot Grafana."""
from __future__ import annotations

import argparse
import base64
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import socket
import subprocess
import time
from urllib.error import HTTPError
from urllib.request import Request, urlopen
import zipfile

from playwright.sync_api import sync_playwright

ROOT = Path(__file__).resolve().parents[1]
MODEL = "mock-obs"


def free_ports(count: int) -> list[int]:
    socks = [socket.socket() for _ in range(count)]
    try:
        for s in socks:
            s.bind(("127.0.0.1", 0))
        return [s.getsockname()[1] for s in socks]
    except Exception:
        logs = subprocess.run([*compose, "logs", "--no-color", "grafana", "prometheus"],
                              cwd=ROOT, env=env, capture_output=True, text=True, check=False)
        print(logs.stdout[-4000:], flush=True)
        raise
    finally:
        for s in socks:
            s.close()


def http_json(url: str, method: str = "GET", data=None, token: str | None = None, timeout: int = 6):
    headers = {"Accept": "application/json"}
    if data is not None:
        headers["Content-Type"] = "application/json"
    if token is not None:
        headers["Authorization"] = "Bearer " + token
    raw = json.dumps(data).encode("utf-8") if data is not None else None
    req = Request(url, data=raw, headers=headers, method=method)
    try:
        with urlopen(req, timeout=timeout) as resp:
            return resp.status, json.load(resp)
    except HTTPError as err:
        with err:
            return err.code, json.load(err)


def wait_until(predicate, seconds: int = 90, label: str = "condition"):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        try:
            val = predicate()
            if val:
                return val
        except Exception:
            pass
        time.sleep(0.5)
    raise RuntimeError(f"Timed out waiting for {label}")


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--k6", required=True, type=lambda v: Path(v).resolve(strict=True))
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--browser", default="msedge")
    parser.add_argument("--skip-build", action="store_true")
    args = parser.parse_args()

    suffix = secrets.token_hex(4)
    work = ROOT / "work" / f"s2-obs-{suffix}"
    work.mkdir(parents=True)
    mysql_p, redis_p, gw_p, mock_p, prom_p, graf_p = free_ports(6)

    env = dict(
        os.environ,
        MYSQL_PORT=str(mysql_p),
        REDIS_PORT=str(redis_p),
        GATEWAY_PORT=str(gw_p),
        MOCK_PORT=str(mock_p),
        PROMETHEUS_PORT=str(prom_p),
        GRAFANA_PORT=str(graf_p),
        MOCK_DELAY_MS="120",
        MOCK_STREAM_INTERVAL_MS="35",
        MOCK_STREAM_CHUNKS="5",
        NO_PROXY="localhost,127.0.0.1",
        M7_DEMO_DB_URL=f"jdbc:mysql://127.0.0.1:{mysql_p}/llm_gateway?allowPublicKeyRetrieval=true&useSSL=false&serverTimezone=UTC",
        ENCRYPTION_KEY=base64.b64encode(secrets.token_bytes(32)).decode(),
    )
    for secret_name in ("MYSQL_ROOT_PASSWORD", "DB_PASSWORD", "JWT_SECRET", "M7_DEMO_PASSWORD",
                        "MOCK_UPSTREAM_API_KEY", "GRAFANA_ADMIN_PASSWORD"):
        env[secret_name] = secrets.token_urlsafe(32)

    override = work / "compose.override.yml"
    override.write_text(
        "services:\n"
        "  mock-upstream:\n"
        "    environment:\n"
        "      - MOCK_UPSTREAM_API_KEY\n",
        encoding="utf-8",
    )
    compose = [
        "docker", "compose", "-f", "docker-compose.yml", "-f", str(override),
        "--profile", "observability", "--project-name", f"llm-gateway-obs-{suffix}",
    ]

    gateway = f"http://127.0.0.1:{gw_p}"
    prometheus = f"http://127.0.0.1:{prom_p}"
    grafana = f"http://127.0.0.1:{graf_p}"

    try:
        up_flag = "--no-build" if args.skip_build else "--build"
        subprocess.run([*compose, "up", "-d", up_flag], cwd=ROOT, env=env, check=True, timeout=300)
        wait_until(lambda: http_json(gateway + "/actuator/health")[0] == 200, 90, "gateway health")
        wait_until(lambda: http_json(grafana + "/api/health")[0] == 200, 90, "grafana health")
        wait_until(
            lambda: any(
                t.get("health") == "up"
                for t in http_json(prometheus + "/api/v1/targets")[1].get("data", {}).get("activeTargets", [])
            ),
            60,
            "prometheus target up",
        )
        wait_until(
            lambda: http_json(grafana + "/api/dashboards/uid/llm-gateway-overview")[0] == 200,
            30,
            "grafana auto-provisioned dashboard",
        )

        libs = work / "lib"
        libs.mkdir()
        gateway_jar = ROOT / "gateway/target/gateway-0.1.0-SNAPSHOT.jar"
        with zipfile.ZipFile(gateway_jar) as zf:
            for name in zf.namelist():
                if name.startswith("BOOT-INF/lib/") and name.endswith(".jar"):
                    (libs / Path(name).name).write_bytes(zf.read(name))
        seed_out = subprocess.check_output(["java", "-cp", str(libs / "*"), "deploy/SeedConsoleDemo.java"],
                                           cwd=ROOT, env=env, text=True, timeout=25)
        staff_id = int(re.search(r"M7_STAFF_ID=(\d+)", seed_out)[1])

        admin_jwt = http_json(gateway + "/api/auth/login", "POST",
                              {"username": "m7-admin", "password": env["M7_DEMO_PASSWORD"]})[1]["token"]
        dept = http_json(gateway + "/api/admin/departments", "POST",
                         {"name": "Observability Dept", "initialQuota": 20_000_000}, admin_jwt)[1]
        subprocess.run(["java", "-cp", str(libs / "*"), "deploy/SeedConsoleDemo.java", str(dept["id"])],
                       cwd=ROOT, env=env, check=True, timeout=25)
        shutil.rmtree(libs, ignore_errors=True)

        lead_jwt = http_json(gateway + "/api/auth/login", "POST",
                             {"username": "m7-lead", "password": env["M7_DEMO_PASSWORD"]})[1]["token"]
        http_json(gateway + f"/api/dept/users/{staff_id}/quota", "PATCH",
                  {"version": 0, "delta": 20_000_000}, lead_jwt)
        http_json(gateway + "/api/admin/prices", "PUT",
                  {"model": "mock-load", "inputPrice": 0, "outputPrice": 1_000_000}, admin_jwt)
        http_json(gateway + "/api/admin/prices", "PUT",
                  {"model": MODEL, "inputPrice": 0, "outputPrice": 1_000_000}, admin_jwt)

        # Primary healthy mock channel for mock-load, plus an unreachable channel for MODEL to trigger breaker OPEN (2)
        http_json(gateway + "/api/admin/channels", "POST", {
            "name": "Mock Healthy", "type": "mock", "baseUrl": "http://mock-upstream:8081/v1",
            "apiKey": env["MOCK_UPSTREAM_API_KEY"], "priority": 100, "weight": 1,
            "abilities": [{"groupName": "default", "model": "mock-load"}],
        }, admin_jwt)
        http_json(gateway + "/api/admin/channels", "POST", {
            "name": "Faulty Backup", "type": "mock", "baseUrl": "http://127.0.0.1:9/v1",
            "apiKey": env["MOCK_UPSTREAM_API_KEY"], "priority": 50, "weight": 1,
            "abilities": [{"groupName": "default", "model": MODEL}],
        }, admin_jwt)

        staff_jwt = http_json(gateway + "/api/auth/login", "POST",
                              {"username": "m7-staff", "password": env["M7_DEMO_PASSWORD"]})[1]["token"]
        load_keys = [http_json(gateway + "/api/tokens", "POST", {
            "name": "k6-obs-1", "quota": 20_000_000, "rpmLimit": 0, "tpmLimit": 0,
            "models": ["mock-load", MODEL],
        }, staff_jwt)[1]["key"]]
        for u in range(2, 9):
            uid = int(subprocess.run(
                [*compose, "exec", "-T", "mysql", "sh", "-c",
                 'MYSQL_PWD="$MYSQL_PASSWORD" exec mysql --batch --skip-column-names -u gateway llm_gateway'],
                cwd=ROOT, env=env, check=True, capture_output=True, text=True,
                input=(
                    f"INSERT INTO users(username,password_hash,dept_id,role,account_id) "
                    f"SELECT 'obs-u{u}',password_hash,{int(dept['id'])},1,0 FROM users WHERE username='m7-staff'; "
                    f"SET @u=LAST_INSERT_ID(); INSERT INTO quota_accounts(owner_type,owner_id) VALUES(2,@u); "
                    f"UPDATE users SET account_id=LAST_INSERT_ID() WHERE id=@u; SELECT @u;"
                ),
            ).stdout.strip())
            http_json(gateway + f"/api/dept/users/{uid}/quota", "PATCH",
                      {"version": 0, "delta": 20_000_000}, admin_jwt)
            u_jwt = http_json(gateway + "/api/auth/login", "POST",
                              {"username": f"obs-u{u}", "password": env["M7_DEMO_PASSWORD"]})[1]["token"]
            load_keys.append(http_json(gateway + "/api/tokens", "POST", {
                "name": f"k6-obs-{u}", "quota": 20_000_000, "rpmLimit": 0, "tpmLimit": 0,
                "models": ["mock-load"],
            }, u_jwt)[1]["key"])
        load_key = ",".join(load_keys)
        limited_key = http_json(gateway + "/api/tokens", "POST", {
            "name": "rl-obs", "quota": 1_000_000, "rpmLimit": 2, "tpmLimit": 100000,
            "models": ["mock-load"],
        }, staff_jwt)[1]["key"]

        # Trigger upstream connection failures to trip Faulty Backup circuit breaker to OPEN (2), and RPM rejections
        for _ in range(6):
            http_json(gateway + "/v1/chat/completions", "POST", {
                "model": MODEL, "max_tokens": 5, "messages": [{"role": "user", "content": "probe"}],
            }, load_keys[0])
        for _ in range(8):
            http_json(gateway + "/v1/chat/completions", "POST", {
                "model": "mock-load", "max_tokens": 5, "messages": [{"role": "user", "content": "rl"}],
            }, limited_key)

        # Drive k6 non-streaming rate and concurrent SSE streaming simultaneously so PENDING bills, TTFT, and QPS show live curves
        k6_rate_env = dict(os.environ, LOAD_CASE="rate", LOAD_RATE="30", LOAD_VUS="60", LOAD_DURATION="25",
                           LOAD_BASE_URL=gateway, LOAD_REQUEST_KEY=load_key, NO_PROXY="localhost,127.0.0.1",
                           LOAD_SUMMARY=str(work / "rate.json"))
        k6_stream_env = dict(os.environ, LOAD_CASE="stream", LOAD_RATE="0", LOAD_VUS="24", LOAD_DURATION="25",
                             LOAD_BASE_URL=gateway, LOAD_REQUEST_KEY=load_key, NO_PROXY="localhost,127.0.0.1",
                             LOAD_SUMMARY=str(work / "stream.json"))

        p_rate = subprocess.Popen([str(args.k6), "run", "--quiet", "--no-usage-report", str(ROOT / "loadtest/gateway.js")],
                                  cwd=ROOT, env=k6_rate_env, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        p_stream = subprocess.Popen([str(args.k6), "run", "--quiet", "--no-usage-report", str(ROOT / "loadtest/gateway.js")],
                                    cwd=ROOT, env=k6_stream_env, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)

        # Wait ~18s into the active 25s k6 run so Prometheus has scraped 3-4 active intervals AND PENDING bills are live in-flight!
        time.sleep(18)

        args.output.parent.mkdir(parents=True, exist_ok=True)
        with sync_playwright() as pw:
            browser = pw.chromium.launch(channel=args.browser, headless=True)
            page = browser.new_page(viewport={"width": 1600, "height": 1280})
            page.goto(f"{grafana}/d/llm-gateway-overview?orgId=1&from=now-5m&to=now&theme=dark&kiosk",
                      wait_until="domcontentloaded", timeout=30000)
            page.get_by_text("请求吞吐率 (Requests / sec)").wait_for(timeout=25000)
            page.get_by_text("首 Token 延迟分位数 (TTFT P50 / P95 / P99)").wait_for(timeout=25000)
            page.get_by_text("部门分片快慢路径与 Batch 队列积压").wait_for(timeout=25000)
            time.sleep(5)
            page.screenshot(path=str(args.output), full_page=True)
            browser.close()

        assert p_rate.wait(timeout=45) == 0, "k6 rate stage failed"
        assert p_stream.wait(timeout=45) == 0, "k6 stream stage failed"
        print("GRAFANA_SCREENSHOT_SAVED", args.output, flush=True)
        return 0
    except Exception:
        logs = subprocess.run([*compose, "logs", "--no-color", "grafana", "prometheus"],
                              cwd=ROOT, env=env, capture_output=True, text=True, check=False)
        print(logs.stdout[-4000:], flush=True)
        raise
    finally:
        subprocess.run([*compose, "down", "--volumes"], cwd=ROOT, env=env, check=False, timeout=120)
        shutil.rmtree(work, ignore_errors=True)


if __name__ == "__main__":
    raise SystemExit(main())
