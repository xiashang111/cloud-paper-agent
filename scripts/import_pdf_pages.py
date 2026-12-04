#!/usr/bin/env python3
"""把 extract_pdf_pages.py 的产物分批灌入云端页级向量库。

单批 50 个页块：服务端内部按 10 条做 embedding 并写 PostgREST，
避免单次请求体过大或触发云托管请求超时。失败批次重试 2 次，
支持 --start-batch 断点续传（幂等键 = doi + page + chunkIndex）。

用法：
    set PAPER_ADMIN_TOKEN=...            # Windows CMD
    python scripts/import_pdf_pages.py --base-url http://127.0.0.1:18123/api
    python scripts/import_pdf_pages.py --base-url https://<后端域名>/api --start-batch 30

token 也可从项目根目录 .env 读取（按 Java properties 规则，仅行首 # 为注释）。
"""
from __future__ import annotations

import argparse
import json
import os
import pathlib
import sys
import time
import urllib.error
import urllib.request

ROOT = pathlib.Path(__file__).resolve().parents[1]
DEFAULT_INPUT = pathlib.Path(__file__).with_name("pdf_pages_export.json")
BATCH_SIZE = 50
MAX_RETRY = 2
TIMEOUT = 180


def read_env_token() -> str:
    token = os.environ.get("PAPER_ADMIN_TOKEN", "").strip()
    if token:
        return token
    env_file = ROOT / ".env"
    if env_file.exists():
        for line in env_file.read_text(encoding="utf-8").splitlines():
            s = line.strip()
            if s.startswith("PAPER_ADMIN_TOKEN="):
                return s.split("=", 1)[1].strip()
    return ""


def post_batch(url: str, token: str, batch: list[dict], source: str) -> dict:
    body = json.dumps({"source": source, "pages": batch}, ensure_ascii=False).encode("utf-8")
    req = urllib.request.Request(
        url, data=body, method="POST",
        headers={"Content-Type": "application/json; charset=utf-8",
                 "X-Admin-Token": token},
    )
    with urllib.request.urlopen(req, timeout=TIMEOUT) as resp:
        return json.loads(resp.read().decode("utf-8"))


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--base-url", default="http://127.0.0.1:18123/api")
    parser.add_argument("--input", default=str(DEFAULT_INPUT))
    parser.add_argument("--start-batch", type=int, default=0)
    parser.add_argument("--limit-batch", type=int, default=0, help="只导入前 N 批，用于试跑")
    args = parser.parse_args()

    token = read_env_token()
    if not token:
        raise SystemExit("缺少 PAPER_ADMIN_TOKEN：请设置环境变量或写入项目根目录 .env")

    payload = json.loads(pathlib.Path(args.input).read_text(encoding="utf-8"))
    pages = payload.get("pages", [])
    source = payload.get("source", "zotero-pdf")
    url = args.base_url.rstrip("/") + "/ai/paper_app/library/pages/import"
    batches = [pages[i:i + BATCH_SIZE] for i in range(0, len(pages), BATCH_SIZE)]
    if args.limit_batch:
        batches = batches[:args.limit_batch]
    print(f"共 {len(pages)} 个页块 / {len(batches)} 批（每批 {BATCH_SIZE}）-> {url}")

    totals = {"total": 0, "inserted": 0, "skipped": 0, "errors": 0}
    started = time.time()
    for idx in range(args.start_batch, len(batches)):
        batch = batches[idx]
        result = None
        for attempt in range(MAX_RETRY + 1):
            try:
                result = post_batch(url, token, batch, source)
                break
            except Exception as exc:  # noqa: BLE001
                if attempt == MAX_RETRY:
                    print(f"  [{idx + 1}/{len(batches)}] 失败，跳过：{str(exc)[:120]}", flush=True)
                    totals["errors"] += len(batch)
                    break
                time.sleep(2 * (attempt + 1))
        if result is None:
            continue
        for k in ("total", "inserted", "skipped"):
            totals[k] += int(result.get(k, 0))
        errs = result.get("errors") or []
        if errs:
            totals["errors"] += len(errs)
            print(f"  [{idx + 1}/{len(batches)}] 服务端错误: {str(errs)[:160]}", flush=True)
        if (idx + 1) % 10 == 0 or idx + 1 == len(batches):
            elapsed = time.time() - started
            print(f"  [{idx + 1}/{len(batches)}] 累计 inserted={totals['inserted']} "
                  f"skipped={totals['skipped']} errors={totals['errors']} "
                  f"耗时={elapsed:.0f}s", flush=True)
    print("导入完成:", totals)
    if totals["errors"]:
        sys.exit(1)


if __name__ == "__main__":
    main()
