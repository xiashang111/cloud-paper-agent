"""校验 .env 中的 CLOUDBASE_API_KEY 能否访问云端 PostgreSQL 网关。

用途：轮换密钥后先跑这个脚本，确认凭证有效再部署，避免把坏 Key 推上线。
全程不打印密钥明文，只打印长度、JWT 载荷里的非敏感字段和 HTTP 状态码。

用法：
    python scripts/verify_cloudbase_key.py

正确的凭证来源（容易拿错，务必区分）：
    腾讯云开发控制台 -> 环境 -> 身份认证/API Key 管理（token-management）
    需要的是「API Key / 服务端密钥」（管理员权限、长期有效），
    不是 Publishable Key（匿名权限），也不是浏览器登录态的 access_token。

常见失败：
    401 INVALID_CREDENTIALS -> 凭证无效/被撤销/复制不完整/拿错类型
    403 / 空数组            -> 凭证有效但权限不足（通常是 Publishable Key）
"""
from __future__ import annotations

import base64
import json
import pathlib
import re
import urllib.error
import urllib.request

ROOT = pathlib.Path(__file__).resolve().parents[1]
ENV_FILE = ROOT / ".env"
ENV_ID = "puny-sole-d8grjs79ka02089ab"
RDB_BASE = f"https://{ENV_ID}.api.tcloudbasegateway.com/v1/rdb"
LEGAL = re.compile(r"[A-Za-z0-9._-]")


def read_key() -> str:
    if not ENV_FILE.exists():
        raise SystemExit(f"找不到 {ENV_FILE}")
    match = re.search(r"^CLOUDBASE_API_KEY\s*=\s*(.*)$",
                      ENV_FILE.read_text(encoding="utf-8"), re.MULTILINE)
    if not match:
        raise SystemExit(".env 中没有 CLOUDBASE_API_KEY")
    return match.group(1).strip()


def inspect(key: str) -> bool:
    """返回 False 表示凭证格式已经不可能是有效 JWT，无需再打网关。"""
    print(f"长度: {len(key)}")
    parts = key.split(".")
    print(f"JWT 段数: {len(parts)}，各段长度: {[len(p) for p in parts]}")
    illegal = [(i, c) for i, c in enumerate(key) if not LEGAL.match(c)]
    if illegal:
        print(f"非法字符: {len(illegal)} 个  <-- JWT 只允许 A-Za-z0-9._-")
        for i, c in illegal[:12]:
            print(f"  位置 {i}: {c!r} U+{ord(c):04X}")
        return False
    try:
        payload = json.loads(base64.urlsafe_b64decode(parts[1] + "=" * (-len(parts[1]) % 4)))
        print("载荷: project_id=%s role=%s" % (payload.get("project_id"), payload.get("role")))
        if payload.get("project_id") != ENV_ID:
            print("  <-- 环境 ID 不匹配，检查是否复制了其他环境的 Key")
        if payload.get("role") != "service_role":
            print("  <-- 不是 service_role，可能拿成了 Publishable Key 或登录态 token")
    except Exception as exc:  # noqa: BLE001
        print(f"载荷解析失败: {str(exc)[:100]}")
    return True


def probe(url: str, method: str, body: dict | None, key: str, label: str) -> int:
    data = json.dumps(body).encode("utf-8") if body is not None else None
    request = urllib.request.Request(
        url,
        data=data,
        method=method,
        headers={
            "Authorization": "Bearer " + key,
            "Content-Type": "application/json",
            "Accept": "application/json",
        },
    )
    try:
        with urllib.request.urlopen(request, timeout=20) as response:
            print(f"{label}: HTTP {response.status}  OK")
            return response.status
    except urllib.error.HTTPError as exc:
        detail = exc.read().decode("utf-8", errors="replace")[:180]
        print(f"{label}: HTTP {exc.code}  {detail}")
        return exc.code
    except Exception as exc:  # noqa: BLE001
        print(f"{label}: 请求失败 {str(exc)[:120]}")
        return -1


def main() -> None:
    key = read_key()
    print("=== 凭证格式检查（不打印密钥）===")
    if not inspect(key):
        print("\n=== 结论 ===")
        print("凭证里混入了注释文字/空格，内容已被破坏，网关必然返回 401。")
        print("请从控制台 API Key 管理页重新整段复制，确保该行只有 Key 本身，")
        print("没有中文说明、没有行内注释、没有换行；复制后再运行本脚本。")
        return
    print("\n=== 实测云端网关 ===")
    sql_result = probe(RDB_BASE + "/exec-pgsql", "POST",
                        {"sql": "SELECT 1 AS ok", "parameters": []}, key, "SQL 网关")
    rest_result = probe(RDB_BASE + "/rest/papers?select=doi&limit=1", "GET",
                         None, key, "PostgREST")
    print("\n=== 结论 ===")
    if sql_result == 200 and rest_result == 200:
        print("凭证有效，可以重新部署。")
    elif sql_result == 401 or rest_result == 401:
        print("401 INVALID_CREDENTIALS：凭证无效。请重新从控制台 API Key 管理页整段复制，")
        print("确认没有空格/换行/截断，且是服务端 API Key；复制后可再次运行本脚本。")
    else:
        print("未能确认凭证有效，请根据上述状态码排查。")


if __name__ == "__main__":
    main()
