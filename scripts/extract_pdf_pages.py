#!/usr/bin/env python3
"""单用户 PDF 全文 ETL（离线阶段）：把 Zotero 里的 PDF 抽成「页级文本块」。

只读打开 D:\\Zotero\\zotero.sqlite 与 storage 下的 PDF，用 PyMuPDF 逐页抽取文本，
按段落边界分块，输出的每个块都带有 **PDF 物理页码**，供云端灌库后做页码级引用。

设计取舍：
- ETL 放在离线脚本，不进 Spring Boot 容器：CloudRun 会缩容到 0，容器内后台线程
  解析长任务会丢；且运行时不需要 PDFBox/Tika 这类重依赖，云端镜像保持精简。
- 幂等键与云端 papers 表一致：有 DOI 用 DOI，否则用 zotero:<ZoteroKey>。
- 只导出「父条目已在文献主档里」的 PDF，避免产生无法被引用校验通过的孤儿页。

用法：
    python scripts/extract_pdf_pages.py [ZOTERO_DIR] [OUTPUT_JSON]

产物由 scripts/import_pdf_pages.py 分批 POST 到云端 /library/pages/import。
"""
from __future__ import annotations

import json
import re
import sqlite3
import sys
from datetime import datetime, timezone
from pathlib import Path

import pymupdf as fitz  # PyMuPDF（新包名，避免 fitz 弃用告警）

DEFAULT_ZOTERO = Path(r"D:\Zotero")
DEFAULT_OUT = Path(__file__).with_name("pdf_pages_export.json")
MAIN_EXPORT = Path(__file__).with_name("zotero_export.json")

# 覆盖全文比省几次 embedding 更重要：页码级引用必须能命中论文后半部分（实验/结论）。
# 单块控制在 embedding 模型的输入上限内，每篇 60 块足以覆盖绝大多数期刊论文与预印本。
CHUNK_CHARS = 1500          # 单块目标长度
CHUNK_HARD_MAX = 1800       # 单块硬上限
OVERLAP_CHARS = 100         # 块间重叠，避免句子被切断
MAX_CHUNKS_PER_PAPER = 60
MIN_PAGE_CHARS = 60         # 短于此认为空白页 / 纯图页
CONTROL_RE = re.compile(r"[\x00-\x08\x0b\x0c\x0e-\x1f\x7f]")
SPACE_RE = re.compile(r"[ \t\u00a0]+")
NEWLINE_RE = re.compile(r"\n{3,}")
MAIN_TYPES = ("journalArticle", "preprint", "conferencePaper",
              "bookSection", "book", "thesis", "report", "webpage")


def open_readonly(db_path: Path) -> sqlite3.Connection:
    uri = "file:///" + str(db_path).replace("\\", "/").lstrip("/") + "?mode=ro&immutable=1"
    return sqlite3.connect(uri, uri=True)


def load_library_keys() -> tuple[set[str], dict[int, str], dict[int, str], dict[int, str]]:
    """返回 (stable key 集合, itemID->stable key, itemID->标题, itemID->ZoteroKey)。

    复刻 Java 端 PaperLibraryService.stableKey 的规则，保证页块能挂到正确的文献上。
    """
    con = open_readonly(DEFAULT_ZOTERO / "zotero.sqlite")
    try:
        cur = con.cursor()
        fields: dict[int, dict[str, str]] = {}
        for item_id, name, value in cur.execute("""
            SELECT id.itemID, f.fieldName, v.value
            FROM itemData id
            JOIN fields f ON id.fieldID = f.fieldID
            JOIN itemDataValues v ON id.valueID = v.valueID
        """):
            fields.setdefault(item_id, {})[name] = value

        rows = cur.execute("""
            SELECT i.itemID, i.key, it.typeName
            FROM items i JOIN itemTypes it ON i.itemTypeID = it.itemTypeID
            WHERE it.typeName IN ({})
              AND i.itemID NOT IN (SELECT itemID FROM deletedItems)
        """.format(",".join("?" * len(MAIN_TYPES))), MAIN_TYPES).fetchall()

        title_by_id: dict[int, str] = {}
        item_keys: dict[int, str] = {}
        stable: dict[int, str] = {}
        for item_id, zotero_key, _item_type in rows:
            f = fields.get(item_id, {})
            title = (f.get("title") or "").strip()
            if not title:
                continue
            doi = (f.get("DOI") or "").strip()
            key = doi if doi else "zotero:" + (zotero_key or title)
            title_by_id[item_id] = title
            item_keys[item_id] = zotero_key
            stable[item_id] = key
        return set(stable.values()), stable, title_by_id, item_keys
    finally:
        con.close()


def load_existing_keys() -> set[str]:
    """从 zotero_export.json 推导云端 papers 表里应有的 key（含 DOI 重复合并）。"""
    if not MAIN_EXPORT.exists():
        return set()
    payload = json.loads(MAIN_EXPORT.read_text(encoding="utf-8"))
    keys = set()
    for p in payload.get("papers", []):
        doi = (p.get("doi") or "").strip()
        zkey = (p.get("zoteroKey") or "").strip()
        title = (p.get("title") or "").strip()
        keys.add(doi if doi else "zotero:" + (zkey or title))
    return keys


def clean_page_text(raw: str) -> str:
    text = CONTROL_RE.sub(" ", raw or "")
    text = text.replace("\u00ad", "").replace("\ufeff", "")
    text = SPACE_RE.sub(" ", text)
    text = NEWLINE_RE.sub("\n\n", text)
    # 去掉每行首尾空白，但保留段落之间的换行
    lines = [line.strip() for line in text.splitlines()]
    return "\n".join(lines).strip()


def split_page(text: str) -> list[str]:
    """按段落边界把长页切成 <= CHUNK_HARD_MAX 的块，块尾带 OVERLAP 重叠。"""
    if len(text) <= CHUNK_CHARS:
        return [text]
    chunks: list[str] = []
    start = 0
    n = len(text)
    while start < n and len(chunks) < MAX_CHUNKS_PER_PAPER:
        end = min(start + CHUNK_CHARS, n)
        if end < n:
            # 在窗口末段寻找自然断点（换行优先，其次句号）
            window = text[start + CHUNK_CHARS - 200: end]
            newline = window.rfind("\n")
            period = window.rfind(". ")
            cut = max(newline, period)
            if cut > 0:
                end = start + CHUNK_CHARS - 200 + cut + 1
        chunk = text[start:end].strip()
        if len(chunk) >= MIN_PAGE_CHARS:
            chunks.append(chunk[:CHUNK_HARD_MAX])
        if end >= n:
            break
        start = max(start + 1, end - OVERLAP_CHARS)
    return chunks


def iter_pdf_attachments(con: sqlite3.Connection, storage: Path, zotero_dir: Path):
    cur = con.cursor()
    rows = cur.execute("""
        SELECT ia.itemID, ia.parentItemID, ia.path, i.key
        FROM itemAttachments ia JOIN items i ON i.itemID = ia.itemID
        WHERE ia.contentType = 'application/pdf'
          AND ia.path LIKE 'storage:%'
          AND ia.itemID NOT IN (SELECT itemID FROM deletedItems)
        ORDER BY ia.parentItemID, ia.itemID
    """).fetchall()
    for _attachment_id, parent_id, raw_path, attachment_key in rows:
        rel = (raw_path or "").split("storage:", 1)[-1].lstrip("/\\")
        if not rel.lower().endswith(".pdf"):
            continue
        pdf = storage / attachment_key / rel
        if not pdf.is_file():
            pdf = zotero_dir / "storage" / attachment_key / Path(rel).name
        if pdf.is_file():
            yield parent_id, pdf


def main() -> None:
    zotero_dir = Path(sys.argv[1]) if len(sys.argv) > 1 else DEFAULT_ZOTERO
    out_path = Path(sys.argv[2]) if len(sys.argv) > 2 else DEFAULT_OUT
    db_path = zotero_dir / "zotero.sqlite"
    if not db_path.exists():
        raise SystemExit(f"找不到 Zotero 数据库：{db_path}")
    if not (zotero_dir / "storage").is_dir():
        raise SystemExit(f"找不到 Zotero 附件目录：{zotero_dir / 'storage'}")

    _all_keys, stable, title_by_id, _item_keys = load_library_keys()
    existing = load_existing_keys()
    con = open_readonly(db_path)
    pages: list[dict] = []
    stats = {"pdfFound": 0, "pdfOpened": 0, "pdfSkippedNoParent": 0,
             "pdfSkippedNoKey": 0, "pdfSkippedDuplicate": 0, "pdfFailed": 0,
             "pagesRead": 0, "pagesKept": 0, "pagesEmpty": 0, "chunksWritten": 0,
             "papersCovered": set(), "truncatedPapers": 0}
    seen_papers: set[str] = set()
    seen_chunks: set[tuple[str, int, int]] = set()
    try:
        for parent_id, pdf in iter_pdf_attachments(con, zotero_dir / "storage", zotero_dir):
            stats["pdfFound"] += 1
            if parent_id is None or parent_id not in stable:
                stats["pdfSkippedNoParent"] += 1
                continue
            key = stable[parent_id]
            if key not in existing:
                stats["pdfSkippedNoKey"] += 1
                continue
            # 同一父条目挂多个 PDF 时只取第一份，避免页码冲突导致内容互相覆盖
            if key in seen_papers:
                stats["pdfSkippedDuplicate"] += 1
                continue
            seen_papers.add(key)
            try:
                doc = fitz.open(str(pdf))
            except Exception as exc:  # noqa: BLE001
                stats["pdfFailed"] += 1
                print(f"  ! 打开失败 {pdf.name}: {str(exc)[:80]}")
                continue
            stats["pdfOpened"] += 1
            paper_chunks = 0
            try:
                for page_no, page in enumerate(doc, start=1):
                    stats["pagesRead"] += 1
                    text = clean_page_text(page.get_text("text"))
                    if len(text) < MIN_PAGE_CHARS:
                        stats["pagesEmpty"] += 1
                        continue
                    for idx, chunk in enumerate(split_page(text)):
                        if paper_chunks >= MAX_CHUNKS_PER_PAPER:
                            break
                        chunk_key = (key, page_no, idx)
                        if chunk_key in seen_chunks:
                            continue
                        seen_chunks.add(chunk_key)
                        pages.append({
                            "doi": key,
                            "title": title_by_id.get(parent_id, ""),
                            "page": page_no,
                            "chunkIndex": idx,
                            "text": chunk,
                        })
                        paper_chunks += 1
                    stats["pagesKept"] += 1
                    if paper_chunks >= MAX_CHUNKS_PER_PAPER:
                        stats["truncatedPapers"] += 1
                        break
            finally:
                doc.close()
            if paper_chunks:
                stats["papersCovered"].add(key)
            stats["chunksWritten"] += paper_chunks
            if stats["pdfOpened"] % 10 == 0:
                print(f"  已处理 {stats['pdfOpened']} 篇 PDF / {stats['chunksWritten']} 个页块", flush=True)
    finally:
        con.close()

    stats["papersCovered"] = len(stats["papersCovered"])
    payload = {
        "source": "zotero-pdf",
        "generatedAt": datetime.now(timezone.utc).isoformat(timespec="seconds"),
        "chunkChars": CHUNK_CHARS,
        "maxChunksPerPaper": MAX_CHUNKS_PER_PAPER,
        "stats": stats,
        "pages": pages,
    }
    out_path.write_text(json.dumps(payload, ensure_ascii=False), encoding="utf-8")
    size_mb = out_path.stat().st_size / 1024 / 1024
    print(f"\n导出完成 -> {out_path} ({size_mb:.1f} MB)")
    for k, v in stats.items():
        print(f"  {k}: {v}")
    print("下一步：python scripts/import_pdf_pages.py 分批灌入云端")


if __name__ == "__main__":
    main()
