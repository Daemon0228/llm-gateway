"""Run the M7 browser demo against an isolated local gateway and a real Harness checkout."""
from __future__ import annotations

import argparse
import base64
from datetime import datetime, timedelta, timezone
import json
import os
from pathlib import Path
import re
import secrets
import socket
import subprocess
import sys
import time
import urllib.error
import urllib.request
import zipfile

from playwright.sync_api import sync_playwright

ROOT = Path(__file__).resolve().parent.parent
JAVA = str(Path(os.environ["JAVA_HOME"]) / "bin" / ("java.exe" if os.name == "nt" else "java"))
MODEL = "mock-console"


def free_port():
    with socket.socket() as listener:
        listener.bind(("127.0.0.1", 0))
        return listener.getsockname()[1]


def http(base, path, method="GET", token=None, body=None):
    headers = {"Accept": "application/json"}
    if token:
        headers["Authorization"] = "Bearer " + token
    if body is not None:
        headers["Content-Type"] = "application/json"
    request = urllib.request.Request(base + path, data=None if body is None else json.dumps(body).encode(),
                                     headers=headers, method=method)
    try:
        with urllib.request.urlopen(request, timeout=8) as reply:
            return reply.status, json.load(reply)
    except urllib.error.HTTPError as ex:
        with ex:
            return ex.code, json.load(ex)


def until(check, seconds=30):
    end = time.monotonic() + seconds
    while time.monotonic() < end:
        try:
            value = check()
            if value:
                return value
        except (OSError, ValueError):
            pass
        time.sleep(.2)
    raise RuntimeError("Timed out waiting for the demo service; inspect its log")


def wait_up(base):
    until(lambda: http(base, "/actuator/health")[0] == 200)


def package_libs(jar, directory):
    directory.mkdir()
    with zipfile.ZipFile(jar) as source:
        for name in source.namelist():
            if name.startswith("BOOT-INF/lib/") and name.endswith(".jar"):
                (directory / Path(name).name).write_bytes(source.read(name))


def seed_harness(source, directory):
    archive = directory / "harness.zip"
    subprocess.run(["git", "-c", "core.autocrlf=false", "-C", str(source), "archive", "--format=zip",
                    "-o", str(archive), "e3ccd01"], check=True)
    checkout = directory / "harness"
    with zipfile.ZipFile(archive) as package:
        package.extractall(checkout)
    subprocess.run(["git", "apply", "--directory=" + checkout.relative_to(ROOT).as_posix(),
                    "integrations/harness/gateway.patch"], cwd=ROOT, check=True)
    return checkout


def login(page, username, password):
    page.get_by_label("账号", exact=True).fill(username)
    page.get_by_label("密码", exact=True).fill(password)
    with page.expect_response(lambda response: response.url.endswith("/api/auth/login")
                              and response.request.method == "POST") as result:
        page.get_by_role("button", name="登录", exact=True).click()
    assert result.value.status == 200, "Login failed"
    page.get_by_role("heading", name="用量总览").wait_for()
    return result.value.json()["token"]


def open_tab(page, name):
    page.get_by_role("navigation").get_by_role("button", name=name, exact=True).click()
    page.get_by_role("heading", name=name, exact=True).wait_for()


def save_price(page, input_price, output_price, cached=None):
    open_tab(page, "模型价格")
    page.get_by_role("button", name="添加模型价格").click()
    page.get_by_label("模型", exact=True).fill(MODEL)
    page.get_by_label("输入单价", exact=True).fill(str(input_price))
    page.get_by_label("输出单价", exact=True).fill(str(output_price))
    if cached is not None:
        page.get_by_label("缓存命中输入单价").fill(str(cached))
    page.get_by_role("button", name="保存价格").click()
    page.get_by_role("status").get_by_text("模型价格已保存。").wait_for()


def add_channel(page, name, url, key, priority):
    open_tab(page, "上游渠道")
    page.get_by_role("button", name="新建渠道").click()
    page.get_by_label("渠道名称").fill(name)
    page.get_by_label("上游 Base URL").fill(url)
    page.get_by_label("上游 API Key").fill(key)
    page.get_by_label("优先级").fill(str(priority))
    page.get_by_label("模型能力").fill("default," + MODEL)
    page.get_by_role("button", name="保存渠道").click()
    page.get_by_role("status").get_by_text("渠道与路由能力已保存。").wait_for()


def run_harness(checkout, directory, gateway, key, env):
    harness_env = {k: v for k, v in env.items() if k not in ("DB_PASSWORD", "MYSQL_ROOT_PASSWORD",
        "M7_DEMO_PASSWORD", "ENCRYPTION_KEY", "JWT_SECRET", "MOCK_UPSTREAM_API_KEY")}
    harness_env.update(LLM_BASE_URL=gateway+"/v1", LLM_API_KEY=key, LLM_MODEL=MODEL, LLM_GATEWAY_MODE="1",
                       LLM_MAX_TOKENS="128", LLM_STREAM="0", EVAL_WS_ROOT=str(directory/"eval"),
                       PYTHON_DOTENV_DISABLED="1", PYTEST_DISABLE_PLUGIN_AUTOLOAD="1", PYTHONUTF8="1")
    with (directory/"harness.log").open("wb") as log:
        subprocess.run([sys.executable,"eval/run_eval.py","--tag","m7","--tasks","t01_discount_rounding",
                        "--configs","baseline","--max-steps","3"], cwd=checkout, env=harness_env,
                       stdout=log, stderr=subprocess.STDOUT, check=True, timeout=90)
    results = checkout/"runs/eval/m7"
    result = json.loads((results/"results.jsonl").read_text(encoding="utf-8"))
    assert result["resolved"] and result["steps"] == 2 and not result["tests_modified"]
    calls = [item for line in (results/"baseline/t01_discount_rounding.trace.jsonl").read_text(encoding="utf-8").splitlines()
             if (item := json.loads(line))["type"] == "llm_call"]
    assert len(calls) == 2
    return calls


def exercise(browser, console, gateway, primary, backup, credential, password, staff_id, run_fixture, checkout,
             directory, env, stop_primary, gateway_log):
    admin = browser.new_page(viewport={"width": 1440, "height": 940})
    admin.goto(console)
    admin.get_by_role("heading", name="登录管理台").wait_for()
    admin.screenshot(path=str(directory/"login.png"))
    admin_jwt = login(admin, "m7-admin", password)
    save_price(admin, 1000000, 2000000, 500000)
    add_channel(admin, "评测渠道", primary, credential, 100)
    add_channel(admin, "备用渠道", backup + "/v1", credential, 10)
    admin.get_by_role("row").filter(has_text="备用渠道").get_by_role("button", name="连接测试").click()
    admin.get_by_role("status").get_by_text("「备用渠道」连接成功", exact=False).wait_for()

    open_tab(admin, "部门预算")
    admin.get_by_label("部门名称").fill("研发部")
    admin.get_by_label("初始预算（微元）").fill("100000000")
    with admin.expect_response(lambda res: res.url.endswith("/api/admin/departments")
                               and res.request.method == "POST") as res:
        admin.get_by_role("button", name="创建部门").click()
    assert res.value.status == 201
    department = res.value.json()
    assert department["quota"] == 100000000
    run_fixture(department["id"])

    lead = browser.new_page(viewport={"width": 1200, "height": 940})
    lead.goto(console)
    login(lead, "m7-lead", password)
    open_tab(lead, "部门预算")
    lead.get_by_label("员工 ID").fill(str(staff_id))
    lead.get_by_label("当前版本号").fill("0")
    lead.get_by_label("额度增减（微元）").fill("30000000")
    with lead.expect_response(lambda res: res.url.endswith("/quota") and res.request.method == "PATCH") as changed:
        lead.get_by_role("button", name="提交调整").click()
    assert changed.value.status == 200 and changed.value.json()["quota"] == 30000000

    staff = browser.new_page(viewport={"width": 1440, "height": 940})
    staff.goto(console)
    employee_jwt = login(staff, "m7-staff", password)
    assert staff.get_by_role("button", name="上游渠道").count() == 0
    open_tab(staff, "API Keys")
    staff.get_by_role("button", name="创建 Key").click()
    staff.get_by_label("名称", exact=True).fill("Harness 演示")
    staff.get_by_label("可用模型").fill(MODEL)
    staff.get_by_label("初始 Key 额度（微元）").fill("10000000")
    staff.get_by_role("button", name="保存 Key").click()
    key_input = staff.get_by_label("新 Key 明文")
    key_input.wait_for()
    key = key_input.input_value()
    assert re.fullmatch(r"sk-[0-9a-f]{48}", key)
    staff.get_by_role("button", name="已保存，关闭").click()
    assert key_input.count() == 0
    calls = run_harness(checkout, directory, gateway, key, env)
    call_ids = [call["gateway_request_id"] for call in calls]
    assert all(re.fullmatch(r"[0-9a-f]{32}", tid) for tid in call_ids)

    def logged_call(request_id):
        status, page = http(gateway, "/api/logs?requestId=" + request_id, token=employee_jwt)
        if status != 200 or not page["items"]:
            return None
        assert len(page["items"]) == 1
        return page["items"][0]

    for call, cost in zip(calls, (38, 41)):
        item = until(lambda: logged_call(call["gateway_request_id"]), 8)
        assert item["cost"] == str(cost) and item["promptTokens"] == call["prompt_tokens"]
        assert item["completionTokens"] == call["completion_tokens"] and item["cachedTokens"] == call["cached_tokens"]
    run_fixture("verify-usage", *call_ids)

    open_tab(staff, "调用日志")
    staff.get_by_label("请求 ID").fill(call_ids[0])
    staff.get_by_role("button", name="查询", exact=True).click()
    row = staff.get_by_role("row").filter(has_text=call_ids[0])
    row.get_by_role("button", name="查看流水").click()
    staff.get_by_role("heading", name="额度流水", exact=True).wait_for()
    for level in ("部门", "个人", "Key"):
        staff.get_by_role("table").get_by_text(re.compile(r"^"+level+r" ·")).first.wait_for()
    staff.screenshot(path=str(directory/"ledger.png"))
    open_tab(staff, "用量总览")
    staff.get_by_role("table").get_by_text(MODEL).wait_for()
    staff.screenshot(path=str(directory/"usage.png"))
    staff.set_viewport_size({"width":390,"height":844})
    assert staff.evaluate("document.documentElement.scrollWidth <= innerWidth")
    staff.screenshot(path=str(directory/"usage-mobile.png"))
    staff.set_viewport_size({"width":1440,"height":940})

    stop_primary()
    payload = {"model":MODEL,"max_tokens":5,"messages":[{"role":"user","content":"hello"}]}
    for _ in range(5):
        assert http(gateway,"/v1/chat/completions","POST",key,payload)[0] == 200
    def fallback_logged():
        status, page = http(gateway, "/api/logs?limit=5", token=employee_jwt)
        return (status == 200 and len(page["items"]) == 5
                and all(item["requestId"] not in call_ids for item in page["items"])
                and any(item["retryCount"] > 0 for item in page["items"]))

    until(fallback_logged, 8)
    open_tab(admin, "上游渠道")
    admin.get_by_role("button", name="刷新状态").click()
    admin.get_by_role("row").filter(has_text="评测渠道").get_by_text("熔断中").wait_for(timeout=4000)
    admin.screenshot(path=str(directory/"channels.png"))

    status, keys = http(gateway,"/api/tokens",token=employee_jwt)
    assert status == 200 and len(keys)==1
    remaining = int(keys[0]["quota"])
    assert remaining == 10_000_000 - 79 - 5 * 13
    save_price(admin, 0, remaining * (1_000_000 // 5))
    assert http(gateway,"/v1/chat/completions","POST",key,payload)[0] == 200
    assert http(gateway,"/v1/chat/completions","POST",key,payload)[0] == 402
    assert http(gateway,"/api/tokens",token=employee_jwt)[1][0]["quota"] == "0"
    open_tab(staff, "API Keys")
    staff.get_by_role("button", name="禁用", exact=True).click()
    staff.get_by_role("button", name="确认禁用").click()
    staff.get_by_role("status").get_by_text("Key 已禁用。", exact=False).wait_for()
    assert http(gateway,"/v1/chat/completions","POST",key,payload)[0] == 401
    prior = gateway_log.read_text(encoding="utf-8",errors="replace").count("Reconciliation completed cleanly")
    until(lambda: gateway_log.read_text(encoding="utf-8",errors="replace").count("Reconciliation completed cleanly") > prior, 20)
    open_tab(admin, "对账差异")
    date = (datetime.now(timezone.utc)-timedelta(days=1)).date().isoformat()
    admin.get_by_label("业务日期（UTC）").fill(date)
    admin.get_by_role("button", name="查询差异").click()
    admin.get_by_text("所选日期没有已记录的差异。").wait_for()
    assert http(gateway,"/api/admin/reconcile/diffs?date="+date,token=admin_jwt) == (
        200, {"date": date, "diffs": []})
    print("M7_DEMO_PASS harness_calls=2 settled_bills=2 harness_cost_micro=79 fallback_calls=5 key_remaining=0 "
          "exhausted_status=402 disabled_status=401 reconcile_diffs=0", flush=True)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--harness", type=Path, required=True)
    parser.add_argument("--browser", default="msedge")
    args = parser.parse_args()
    suffix = secrets.token_hex(4)
    directory = ROOT/"work"/("m7-console-"+suffix)
    directory.mkdir(parents=True)
    print("M7_DEMO_ROOT "+str(directory), flush=True)
    env = os.environ.copy()
    env.update(MYSQL_ROOT_PASSWORD=secrets.token_urlsafe(24), DB_PASSWORD=secrets.token_urlsafe(24),
               ENCRYPTION_KEY=base64.b64encode(secrets.token_bytes(32)).decode(),
               JWT_SECRET=secrets.token_urlsafe(32), M7_DEMO_PASSWORD=secrets.token_urlsafe(24),
               MOCK_UPSTREAM_API_KEY=secrets.token_urlsafe(24), MYSQL_PORT=str(free_port()),
               REDIS_PORT=str(free_port()), SERVER_PORT=str(free_port()), PYTHONUTF8="1",
               NO_PROXY="127.0.0.1,localhost")
    env["DB_URL"] = env["M7_DEMO_DB_URL"] = (
        "jdbc:mysql://127.0.0.1:"+env["MYSQL_PORT"]+"/llm_gateway?allowPublicKeyRetrieval=true&useSSL=false&serverTimezone=UTC")
    env["REDIS_HOST"] = "127.0.0.1"
    env["DB_USERNAME"] = "gateway"
    env["GATEWAY_BILLING_RECONCILE_CRON"] = "0/10 * * * * *"
    gateway = "http://127.0.0.1:"+env["SERVER_PORT"]
    env["GATEWAY_URL"] = gateway
    mock_port, web_port = free_port(), free_port()
    compose = ["docker","compose","--project-name","llm-gateway-m7-"+suffix]
    processes = []
    creation = subprocess.CREATE_NO_WINDOW if os.name=="nt" else 0

    def start(command, log, cwd=ROOT):
        with log.open("wb") as stream:
            process = subprocess.Popen(command, cwd=cwd, env=env, stdout=stream, stderr=subprocess.STDOUT,
                                       creationflags=creation)
        processes.append(process)
        return process

    def stop(process):
        if process.poll() is None:
            process.terminate()
            try:
                process.wait(timeout=8)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait(timeout=8)

    try:
        checkout = seed_harness(args.harness,directory)
        gateway_jar = ROOT/"gateway/target/gateway-0.1.0-SNAPSHOT.jar"
        mock_jar = ROOT/"mock-upstream/target/mock-upstream-0.1.0-SNAPSHOT.jar"
        package_libs(gateway_jar,directory/"lib")
        classpath = os.pathsep.join((str(ROOT/"gateway/target/test-classes"), str(directory/"lib/*")))
        subprocess.run([*compose,"up","-d","--wait","mysql","redis"],cwd=ROOT,env=env,check=True, timeout=100)
        gateway_log = directory/"gateway.log"
        start([JAVA,"-jar",str(gateway_jar)],gateway_log)
        wait_up(gateway)

        seed = [JAVA,"-cp",classpath,"deploy/SeedConsoleDemo.java"]
        staff = subprocess.check_output(seed,cwd=ROOT,env=env,text=True, timeout=20)
        staff_id = int(re.search(r"M7_STAFF_ID=(\d+)",staff)[1])
        def run_fixture(*args):
            subprocess.run([*seed, *map(str, args)], cwd=ROOT, env=env, check=True, timeout=20)

        primary_log = directory/"primary.log"
        primary = start([JAVA,"-cp",classpath,"dev.daemon.gateway.ConsoleDemoUpstream"],primary_log)
        primary_url = until(lambda: re.search(r"http://127\.0\.0\.1:\d+/v1",primary_log.read_text(encoding="utf-8")))
        start([JAVA,"-jar",str(mock_jar),f"--server.port={mock_port}","--mock.delay-ms=0"], directory/"backup.log")
        backup = f"http://127.0.0.1:{mock_port}"
        wait_up(backup)
        web = ROOT/"web"
        start(["node","node_modules/vite/bin/vite.js","preview","--port",str(web_port),"--strictPort"],directory/"web.log",web)
        console=f"http://127.0.0.1:{web_port}"
        until(lambda: urllib.request.urlopen(console,timeout=2).status == 200)
        with sync_playwright() as playwright:
            browser=playwright.chromium.launch(channel=args.browser,headless=True)
            exercise(browser,console,gateway,primary_url[0],backup,env["MOCK_UPSTREAM_API_KEY"],
                     env["M7_DEMO_PASSWORD"],staff_id,run_fixture,checkout,directory,env,
                     lambda:stop(primary),gateway_log)
            browser.close()
    finally:
        for process in reversed(processes):
            stop(process)
        subprocess.run([*compose,"down","--volumes"],cwd=ROOT,env=env, check=False, timeout=90)


if __name__ == "__main__":
    main()
