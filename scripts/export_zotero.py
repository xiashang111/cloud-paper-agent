#!/usr/bin/env python3
"""一次性把 Zotero 本地库导出成云端导入接口可接受的 JSON。

只读打开 zotero.sqlite（immutable=1，不会加锁或改动 Zotero 数据），
提取文献主档、作者、分类、标签，输出 scripts/zotero_export.json。

用法：
    python scripts/export_zotero.py [ZOTERO_DB_PATH] [OUTPUT_JSON]

导出后由云端 HTTP 接口导入：
    curl -X POST "$BACKEND/api/ai/paper_app/library/import" \
      -H "X-Admin-Token: $PAPER_ADMIN_TOKEN" -H "Content-Type: application/json" \
      --data-binary @scripts/zotero_export.json

注意：导出后系统即完全云端自洽，运行时不再依赖本地 Zotero。
"""
import json
import sqlite3
import sys
from pathlib import Path

DEFAULT_DB = r"D:\Zotero\zotero.sqlite"
DEFAULT_OUT = Path(__file__).with_name("zotero_export.json")

MAIN_TYPES = ("journalArticle", "preprint", "conferencePaper",
              "bookSection", "book", "thesis", "report", "webpage")


def open_readonly(path: str) -> sqlite3.Connection:
    uri = "file:///" + path.replace("\\", "/").lstrip("/") + "?mode=ro&immutable=1"
    return sqlite3.connect(uri, uri=True)


def fetch_papers(con: sqlite3.Connection):
    cur = con.cursor()

    # 字段值：itemID -> {fieldName: value}
    fields = {}
    for item_id, name, value in cur.execute("""
        SELECT id.itemID, f.fieldName, v.value
        FROM itemData id
        JOIN fields f ON id.fieldID = f.fieldID
        JOIN itemDataValues v ON id.valueID = v.valueID
    """):
        fields.setdefault(item_id, {})[name] = value

    # 作者：按 Zotero 的排序位置拼接
    authors = {}
    for item_id, first, last, order_idx in cur.execute("""
        SELECT ic.itemID, c.firstName, c.lastName, ic.orderIndex
        FROM itemCreators ic JOIN creators c ON ic.creatorID = c.creatorID
        ORDER BY ic.itemID, ic.orderIndex
    """):
        name = " ".join(part for part in (first, last) if part).strip()
        if name:
            authors.setdefault(item_id, []).append(name)

    # 分类（collection）与标签，作为 topics 保留原始信息
    collections = {}
    for item_id, name in cur.execute("""
        SELECT ci.itemID, col.collectionName
        FROM collectionItems ci JOIN collections col ON ci.collectionID = col.collectionID
    """):
        collections.setdefault(item_id, []).append(name)

    tags = {}
    for item_id, name in cur.execute("""
        SELECT it.itemID, t.name FROM itemTags it JOIN tags t ON it.tagID = t.tagID
    """):
        tags.setdefault(item_id, []).append(name)

    # 主文献条目（排除附件 / 笔记 / 标注 / 已删除）
    rows = cur.execute("""
        SELECT i.itemID, i.key, it.typeName
        FROM items i JOIN itemTypes it ON i.itemTypeID = it.itemTypeID
        WHERE it.typeName IN ({})
          AND i.itemID NOT IN (SELECT itemID FROM deletedItems)
        ORDER BY i.itemID
    """.format(",".join("?" * len(MAIN_TYPES))), MAIN_TYPES).fetchall()

    papers = []
    for item_id, zotero_key, item_type in rows:
        f = fields.get(item_id, {})
        title = (f.get("title") or "").strip()
        if not title:
            continue

        year = None
        raw_date = f.get("date") or ""
        for token in raw_date.replace("-", " ").split():
            if len(token) == 4 and token.isdigit() and 1500 <= int(token) <= 2100:
                year = int(token)
                break

        doi = (f.get("DOI") or "").strip() or None
        abstract = (f.get("abstractNote") or "").strip() or None
        venue = (f.get("publicationTitle") or f.get("proceedingsTitle")
                 or f.get("bookTitle") or f.get("repository") or "").strip() or None

        papers.append({
            "doi": doi,
            "title": title,
            "authors": authors.get(item_id, []),
            "year": year,
            "venue": venue,
            "abstractText": abstract,
            "topics": sorted(set(collections.get(item_id, []) + tags.get(item_id, []))),
            "source": "zotero",
            "zoteroKey": zotero_key,
            "itemType": item_type,
            "url": (f.get("url") or "").strip() or None,
            "citationKey": (f.get("citationKey") or "").strip() or None,
        })
    return papers


def main():
    db_path = sys.argv[1] if len(sys.argv) > 1 else DEFAULT_DB
    out_path = Path(sys.argv[2]) if len(sys.argv) > 2 else DEFAULT_OUT
    if not Path(db_path).exists():
        raise SystemExit(f"找不到 Zotero 数据库：{db_path}")

    con = open_readonly(db_path)
    try:
        papers = fetch_papers(con)
    finally:
        con.close()

    with_abstract = sum(1 for p in papers if p["abstractText"])
    with_doi = sum(1 for p in papers if p["doi"])
    payload = {"source": "zotero", "papers": papers}
    out_path.write_text(json.dumps(payload, ensure_ascii=False, indent=2), encoding="utf-8")

    print(f"导出 {len(papers)} 篇文献 -> {out_path}")
    print(f"  带摘要: {with_abstract}  带 DOI: {with_doi}")
    print(f"  分类/标签示例: {papers[0]['topics'][:3] if papers else []}")
    print("下一步：调用云端 /ai/paper_app/library/import 导入")


if __name__ == "__main__":
    main()
