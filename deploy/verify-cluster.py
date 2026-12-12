"""Exercise a disposable two-node cluster and its console with local mock traffic."""
import argparse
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

    page.goto(edge)
    page.get_by_label("账号").fill("m7-staff")
    page.get_by_label("密码").fill(bench.env["M7_DEMO_PASSWORD"])
    button("登录").click()
    button("API Keys").click()
    button("创建 Key").click()
    page.get_by_label("名称", exact=True).fill("批量演示")
    page.get_by_label("初始 Key 额度（微元）").fill("1000000")
    button("保存 Key").click()
    button("用此 Key 新建批次").click()
    page.get_by_label("问题列表").fill("什么是模型网关？\n\n流式输出有什么用？\n如何按请求 ID 对账？")
    submit = button("提交 3 条请求")
    wait_for(lambda: submit.is_enabled(), 25)
    page.screenshot(path=str(bench.directory / "batch-form.png"))
    submit.click()
    page.get_by_role("heading", name="全部完成").wait_for(timeout=40000)
    assert button("查看流水").count() == 3
    with page.expect_download() as downloaded:
        button("导出 JSON").click()
    result = json.loads(downloaded.value.path().read_text(encoding="utf-8"))
    assert result["succeeded"] == result["total"] == 3 and result["failed"] == 0
    assert all(item["result"]["usage"]["completion_tokens"] == 5 for item in result["items"])
    assert len({item["requestId"] for item in result["items"]}) == 3
    page.screenshot(path=str(bench.directory / "batch-results.png"))
    page.set_viewport_size({"width": 390, "height": 844})
    assert page.evaluate("document.documentElement.scrollWidth <= innerWidth")
    page.screenshot(path=str(bench.directory / "batch-mobile.png"), full_page=True)
    button("查看流水").first.click()
    page.get_by_role("heading", name="额度流水").wait_for()
    page.locator("tbody tr").nth(5).wait_for()
    assert page.locator("tbody tr").count() == 6
    assert page.locator("tbody").inner_text().count(result["items"][0]["requestId"]) == 6
    page.close()
    return result["id"]


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--skip-build", action="store_true")
    parser.add_argument("--keep", action="store_true", help="Keep the newly created loopback-only demo after success")
    parser.add_argument("--browser", default="msedge")
    args = parser.parse_args()
    bench = Bench(argparse.Namespace(departments=1, users_per_dept=1, dept_shards=8,
                                     mysql_flush_log_at_trx_commit=None, dept_quota_stage=False))
    project = bench.compose[-1].replace("-m8-", "-cluster-")
    edge_port, prometheus, grafana = free_ports(3)
    bench.env.update(CLUSTER_GATEWAY_IMAGE="llm-gateway:s2-verify", RABBITMQ_PASSWORD=secrets.token_urlsafe(32),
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
  mock-upstream:
    image: llm-gateway-mock:s2-verify
    environment:
      - MOCK_UPSTREAM_API_KEY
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
        bench.seed()
        with sync_playwright() as playwright:
            browser = playwright.chromium.launch(channel=args.browser, headless=True)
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
        assert bench.sql("SELECT COUNT(*) FROM quota_accounts WHERE frozen_quota<>0;").strip() == "0"
        assert bench.sql("SELECT COUNT(*) FROM billing_records WHERE status=1;").strip() == "0"
        print("CLUSTER_PASS nodes_up=2 items=3 settled=3 cost_micro=15 settle_rows=9 frozen=0", flush=True)
        print("EDGE", edge, "GRAFANA", dashboard, "BATCH", job, flush=True)
        keep = args.keep
    finally:
        if not keep:
            bench.docker("down", "--volumes", check=False, timeout=180)


if __name__ == "__main__":
    main()
