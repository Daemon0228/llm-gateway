"""Exercise a disposable two-node cluster and its console with local mock traffic."""
import argparse
import csv
import json
import os
from pathlib import Path
import secrets
import sys
import time

from playwright.sync_api import sync_playwright

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))
sys.dont_write_bytecode = True
from loadtest.run import Bench, free_ports, read_json, wait_ready


def wait_for(check, timeout=90):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        try:
            result = check()
            if result:
                return result
        except (OSError, ValueError):
            pass
        time.sleep(.5)
    raise TimeoutError("Cluster readiness check timed out")


def browser_check(bench, edge, browser):
    page = browser.new_page(viewport={"width": 1440, "height": 940})
    page.set_default_timeout(20000)

    def button(name):
        return page.get_by_role("button", name=name, exact=True)

    def create_batch_key(name, quota):
        button("API Keys").click()
        button("创建 Key").click()
        page.get_by_label("名称", exact=True).fill(name)
        page.get_by_label("初始 Key 额度（微元）").fill(str(quota))
        button("保存 Key").click()
        button("用此 Key 新建批次").click()

    page.goto(edge)
    page.get_by_label("账号").fill("m7-staff")
    page.get_by_label("密码").fill(bench.env["M7_DEMO_PASSWORD"])
    button("登录").click()
    create_batch_key("批量演示", 1_000_000)
    page.get_by_label("问题列表").fill("什么是模型网关？\n\n流式输出有什么用？\n如何按请求 ID 对账？")
    submit = button("提交 3 条请求")
    wait_for(lambda: submit.is_enabled(), 25)
    page.screenshot(path=str(bench.directory / "batch-form.png"))
    # 只中断首次增量读取，保留真实的提交、计费和下一次轮询。
    page.route("**/v1/batches/*?knownSucceeded=*", lambda route: route.abort("connectionreset"), times=1)
    submit.click()
    page.get_by_text("连接暂时中断", exact=False).wait_for()
    page.get_by_role("heading", name="全部完成").wait_for(timeout=40000)
    assert button("查看流水").count() == 3
    with page.expect_download() as downloaded:
        button("导出 JSON").click()
    result = json.loads(downloaded.value.path().read_text(encoding="utf-8"))
    assert result["succeeded"] == result["total"] == 3 and result["failed"] == 0
    assert all(item["result"]["usage"]["completion_tokens"] == 5 for item in result["items"])
    assert len({item["requestId"] for item in result["items"]}) == 3
    assert result["costMicro"] == "15" and result["frozenMicro"] == "0"
    assert all(item["billingStatus"] == "SETTLED" and item["costMicro"] == "5"
               for item in result["items"])
    assert "¥0.000015" in page.locator(".amounts").inner_text()
    assert page.locator(".question").first.inner_text() == "什么是模型网关？"
    page.get_by_label("按状态筛选").select_option("FAILED")
    button("显示全部").wait_for()
    assert button("查看流水").count() == 0
    # 导出始终覆盖整个批次，筛选只影响当前视图。
    with page.expect_download() as downloaded:
        button("导出 CSV").click()
    with downloaded.value.path().open(encoding="utf-8-sig", newline="") as file:
        rows = list(csv.DictReader(file))
    assert [row["请求 ID"] for row in rows] == [item["requestId"] for item in result["items"]]
    assert all(row["实扣（微元）"] == "5" and row["账务状态"] == "SETTLED" for row in rows)
    assert "什么是模型网关" not in str(rows)
    button("显示全部").click()
    assert button("查看流水").count() == 3
    page.screenshot(path=str(bench.directory / "batch-results.png"), full_page=True)
    page.set_viewport_size({"width": 390, "height": 844})
    assert page.evaluate("document.documentElement.scrollWidth <= innerWidth")
    page.screenshot(path=str(bench.directory / "batch-mobile.png"), full_page=True)
    button("查询批次").click()
    button("查看历史").click()
    page.get_by_role("heading", name="批次历史").wait_for()
    assert result["id"] in page.locator(".history").inner_text()
    assert page.evaluate("document.documentElement.scrollWidth <= innerWidth")
    button("查看结果").first.click()
    page.get_by_role("heading", name="全部完成").wait_for()
    assert page.locator(".question").first.inner_text() == "什么是模型网关？"
    button("查看流水").first.click()
    page.get_by_role("heading", name="额度流水").wait_for()
    page.locator("tbody tr").nth(5).wait_for()
    assert page.locator("tbody tr").count() == 6
    assert page.locator("tbody").inner_text().count(result["items"][0]["requestId"]) == 6
    page.set_viewport_size({"width": 1440, "height": 940})
    create_batch_key("额度不足演示", 1)
    question = "如何处理额度不足？"
    page.get_by_label("问题列表").fill(question)
    # 先让网关真正完成创建，再丢弃回执。只有用户明确重试才可发送第二个 POST。
    created_ids, submission_keys = [], []

    def track_submission(request):
        if request.method == "POST" and request.url == edge + "/v1/batches":
            submission_keys.append(request.headers.get("idempotency-key"))

    def lose_receipt(route):
        response = route.fetch()
        created_ids.append(response.json()["id"])
        route.abort("connectionreset")

    page.on("request", track_submission)
    page.route("**/v1/batches", lose_receipt, times=1)
    button("提交 1 条请求").click()
    page.get_by_role("alert").filter(has_text="未收到提交回执").wait_for()
    assert len(created_ids) == len(submission_keys) == 1 and submission_keys[0]
    # 已经确认批次 ID 后，中断第一次详情读取，页面应自动恢复且不再发送 POST。
    page.route(edge + "/v1/batches/" + created_ids[0], lambda route: route.abort("connectionreset"), times=1)
    button("重试提交 1 条请求").click()
    page.get_by_text("正在重新查询进度", exact=False).wait_for()
    page.get_by_role("heading", name="批次已提交").wait_for()
    assert page.locator(".batch-result code").inner_text() == created_ids[0]
    page.screenshot(path=str(bench.directory / "batch-reconnecting.png"))
    draft = button("用 1 条失败项新建草稿")
    draft.wait_for(timeout=40000)
    assert len(submission_keys) == 2 and submission_keys[0] == submission_keys[1]
    assert page.locator(".batch-result code").inner_text() == created_ids[0]
    assert "Key 额度不足" in page.locator(".batch-result").inner_text()
    assert button("查看流水").count() == 0
    page.screenshot(path=str(bench.directory / "batch-failure.png"))
    draft.click()
    assert page.get_by_label("问题列表").input_value() == question
    assert button("提交 1 条请求").is_enabled()
    page.close()
    return result["id"]


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--skip-build", action="store_true")
    parser.add_argument("--keep", action="store_true", help="Keep the newly created loopback-only demo after success")
    parser.add_argument("--low-memory", action="store_true",
                        help="Stop monitoring after checking both nodes, before launching the browser")
    parser.add_argument("--browser", default="msedge")
    args = parser.parse_args()
    bench = Bench(argparse.Namespace(departments=1, users_per_dept=1, dept_shards=8,
                                     mysql_flush_log_at_trx_commit=None, dept_quota_stage=False))
    project = bench.compose[-1].replace("-m8-", "-cluster-")
    edge_port, prometheus, grafana = free_ports(3)
    bench.env.update(MOCK_DELAY_MS="1200", CLUSTER_GATEWAY_IMAGE="llm-gateway:s2-verify",
                     RABBITMQ_PASSWORD=secrets.token_urlsafe(32),
                     GRAFANA_ADMIN_PASSWORD=secrets.token_urlsafe(32), PROMETHEUS_PORT=str(prometheus),
                     GRAFANA_PORT=str(grafana), EDGE_PORT=str(edge_port))
    if args.keep:
        bench.env["M7_DEMO_PASSWORD"] = os.environ["S2_DEMO_PASSWORD"]
    edge = "http://127.0.0.1:" + str(edge_port)
    prom = "http://127.0.0.1:" + str(prometheus)
    dashboard = "http://127.0.0.1:" + str(grafana)
    override = bench.directory / "compose.yml"
    override.write_text("""services:
  edge:
    image: gateway-s2-verify-edge:latest
  mysql:
    command: ["--innodb-buffer-pool-size=64M", "--max-connections=90", "--performance-schema=OFF"]
  rabbitmq:
    environment:
      RABBITMQ_SERVER_ADDITIONAL_ERL_ARGS: "+S 2:2"
  gateway:
    environment: &demo-jvm
      JAVA_TOOL_OPTIONS: "-Xms32m -Xmx256m -XX:ActiveProcessorCount=2 -XX:+UseSerialGC -XX:TieredStopAtLevel=1"
  gateway-peer:
    environment: *demo-jvm
  mock-upstream:
    image: llm-gateway-mock:s2-verify
    environment:
      - MOCK_UPSTREAM_API_KEY
      - JAVA_TOOL_OPTIONS=-Xms24m -Xmx128m -XX:ActiveProcessorCount=2 -XX:+UseSerialGC -XX:TieredStopAtLevel=1
""", encoding="utf-8")
    bench.compose = ["docker", "compose", "-p", project, "-f", "docker-compose.yml",
                     "-f", "compose.cluster.yml", "-f", str(override), "--profile", "observability"]
    print("CLUSTER", project, bench.directory, flush=True)
    keep = False
    try:
        if not args.skip_build:
            bench.docker("build", "gateway", "mock-upstream", "edge", timeout=360)
        bench.docker("up", "--no-build", "-d", timeout=180)
        wait_for(lambda: read_json(bench.gateway + "/actuator/health")["status"] == "UP")
        wait_ready(bench.upstream)
        query = prom + "/api/v1/query?query=up"
        wait_for(lambda: sum(x["value"][1] == "1" for x in read_json(query)["data"]["result"]
                             if x["metric"]["job"] == "llm-gateway") == 2)
        wait_for(lambda: read_json(dashboard + "/api/health")["database"] == "ok")
        assert read_json(dashboard + "/api/search?type=dash-db")
        assert "/v1/batches" in read_json(edge + "/v3/api-docs", timeout=25)["paths"]
        assert bench.sql("SELECT COUNT(*) FROM flyway_schema_history WHERE success=1 AND version='4';").strip() == "1"
        assert bench.sql("""
            SELECT GROUP_CONCAT(column_name ORDER BY seq_in_index) FROM information_schema.statistics
            WHERE table_schema=DATABASE() AND table_name='batch_jobs' AND index_name='idx_batch_user_created_id';
        """).strip() == "user_id,created_at,id"
        browser_args = []
        if args.low_memory:
            bench.docker("stop", "grafana", "prometheus")
            browser_args = ["--disable-gpu", "--disable-extensions", "--renderer-process-limit=2"]
        bench.seed()
        with sync_playwright() as playwright:
            browser = playwright.chromium.launch(channel=args.browser, headless=True, args=browser_args)
            try:
                job = browser_check(bench, edge, browser)
            finally:
                browser.close()
        assert len(job) == 32 and all(c in "0123456789abcdef" for c in job)
        totals = bench.sql(f"""
            SELECT COUNT(*),SUM(b.actual_cost),SUM(b.status=2),
              SUM((SELECT COUNT(*) FROM quota_ledger l WHERE l.request_id=i.request_id AND l.type='SETTLE'))
            FROM batch_items i JOIN billing_records b ON b.request_id=i.request_id WHERE i.job_id='{job}';
        """).strip().split()
        assert totals == ["3", "15", "3", "9"], totals
        # 关闭浏览器后一次核对，减少峰值内存，也检查草稿没有在后台触发新提交。
        counts = bench.sql("""
            SELECT (SELECT COUNT(*) FROM batch_jobs),
                   (SELECT COUNT(*) FROM billing_records),
                   (SELECT COUNT(*) FROM quota_accounts WHERE frozen_quota<>0),
                   (SELECT COUNT(*) FROM billing_records WHERE status=1);
        """).strip().split()
        assert counts == ["2", "3", "0", "0"], counts
        if args.low_memory and args.keep:
            bench.docker("start", "prometheus", "grafana")
        print("CLUSTER_PASS nodes_up=2 flyway=4 jobs=2 settled=3 cost_micro=15 settle_rows=9 frozen=0 "
              "failed_uncharged=1 csv_rows=3 poll_recovered=1 receipt_reused=1 first_read_recovered=1", flush=True)
        print("EDGE", edge, "GRAFANA", dashboard, "BATCH", job, flush=True)
        keep = args.keep
    finally:
        if not keep:
            bench.docker("down", "--volumes", check=False, timeout=180)


if __name__ == "__main__":
    main()
