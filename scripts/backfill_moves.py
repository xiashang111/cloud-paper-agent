#!/usr/bin/env python3
"""一次性把存量 PDF 页块补上修辞功能（move）标签。

规则在 Java 端 PaperPageService.backfillMoves / WritingMove，脚本只负责反复调用
带鉴权的管理接口，直到 remaining=0。服务端只改 metadata.moves，
不重算 embedding、不改 content / 页码，因此可安全重放。

用法：
    python scripts/backfill_moves.py --base-url http://127.0.0.1:18123/api
    python scripts/backfill_moves.py --base-url https://<后端域名>/api --limit 200
    python scripts/backfill_moves.py --dry-run          # 只查看当前打标进度

token 从环境变量 PAPER_ADMIN_TOKEN 或项目根目录 .env 读取。
"""
from __future__ import annotations

import argparse
import json
import os
import pathlib
import sys
import time
import urllib.error
import urllib.parse
import urllib.request

ROOT = pathlib.Path(__file__).resolve().parents[1]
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


def call(url: str, token: str, method: str = "GET", body: dict | None = None):
    data = json.dumps(body, ensure_ascii=False).encode("utf-8") if body is not None else None
    req = urllib.request.Request(
        url, data=data, method=method,
        headers={"Content-Type": "application/json; charset=utf-8",
                 "X-Admin-Token": token, "Accept": "application/json"},
    )
    with urllib.request.urlopen(req, timeout=TIMEOUT) as resp:
        return json.loads(resp.read().decode("utf-8"))


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--base-url", default="http://127.0.0.1:18123/api")
    parser.add_argument("--limit", type=int, default=200, help="单轮处理行数（服务端上限 300）")
    parser.add_argument("--max-rounds", type=int, default=50)
    parser.add_argument("--dry-run", action="store_true", help="只查看打标进度，不写数据")
    args = parser.parse_args()

    base = args.base_url.rstrip("/")
    stats_url = base + "/ai/paper_app/library/stats"
    try:
        stats = call(stats_url, "")
    except Exception as exc:  # noqa: BLE001
        raise SystemExit(f"读取文献库统计失败：{exc}")

    full = stats.get("fullText", {})
    total = int(full.get("chunks", 0) or 0)
    tagged_raw = full.get("movesTagged")
    tagged = int(tagged_raw) if tagged_raw is not None else -1
    print(f"当前页块 {total} 个，已打 move 标签 {tagged} 个")
    if args.dry_run:
        return
    if tagged >= total > 0:
        print("已全部打标，无需回填")
        return

    token = read_env_token()
    if not token:
        raise SystemExit("缺少 PAPER_ADMIN_TOKEN：请设置环境变量或写入项目根目录 .env")
    sync_url = (base + "/ai/paper_app/library/pages/backfill-moves?"
                + urllib.parse.urlencode({"limit": args.limit}))

    updated_total = 0
    for round_no in range(1, args.max_rounds + 1):
        try:
            result = call(sync_url, token, "POST", {})
        except urllib.error.HTTPError as exc:
            raise SystemExit(f"回填接口返回 HTTP {exc.code}：{exc.read().decode('utf-8')[:300]}")
        except Exception as exc:  # noqa: BLE001
            raise SystemExit(f"回填请求失败：{exc}")
        updated = int(result.get("updated", 0) or 0)
        remaining = int(result.get("remaining", -1) or -1)
        updated_total += updated
        errs = result.get("errors") or []
        print(f"  [{round_no}] scanned={result.get('scanned')} updated={updated} "
              f"remaining={remaining} strategy={result.get('strategy')}"
              + (f" errors={str(errs)[:160]}" if errs else ""), flush=True)
        if errs:
            print("  出现错误，已停止；修好后可用同一命令重放", file=sys.stderr)
            sys.exit(1)
        if remaining == 0 or updated == 0:
            break
        time.sleep(0.2)

    print(f"回填完成，累计更新 {updated_total} 个页块")
    final = call(stats_url, "").get("fullText", {})
    print(f"最终：movesTagged={final.get('movesTagged')} / chunks={final.get('chunks')}")


if __name__ == "__main__":
    main()
