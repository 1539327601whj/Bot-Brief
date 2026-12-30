# -*- coding: utf-8 -*-
"""只读探针：核验蛋卷、中证官网对指数 PB / PB 分位 / ROE / 股息率的免费公开字段覆盖情况。

严守项目约定：
- 显式禁用系统代理（ProxyHandler({}) / trust_env=False），避免本机 7890 代理干扰；
- 只读、零重试、单次轻量探查，不碰东财 clist。
"""

from __future__ import annotations

import json
import urllib.request
from typing import Any


def fetch_json(url: str, referer: str, timeout: int = 12) -> tuple[int, Any]:
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    req = urllib.request.Request(
        url,
        headers={
            "Referer": referer,
            "User-Agent": (
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
                "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
            ),
            "Accept": "application/json, text/plain, */*",
        },
    )
    try:
        with opener.open(req, timeout=timeout) as resp:
            status = getattr(resp, "status", 200)
            text = resp.read().decode("utf-8", errors="replace")
            try:
                return status, json.loads(text)
            except json.JSONDecodeError:
                return status, text[:240]
    except Exception as exc:
        return -1, f"{type(exc).__name__}: {exc}"


def probe_danjuan() -> None:
    print("=== 1. 蛋卷估值中心 (danjuanfunds.com/djapi/index_eva/dj) ===")
    status, body = fetch_json(
        "https://danjuanfunds.com/djapi/index_eva/dj",
        "https://danjuanfunds.com/djmodule/value-center",
    )
    print(f"HTTP status={status}")
    if not isinstance(body, dict):
        print("body:", body)
        return
    items = (body.get("data") or {}).get("items") or []
    print(f"total items={len(items)}")
    if not items:
        return
    print("sample keys:", sorted(items[0].keys()))
    pb_ok = sum(1 for x in items if x.get("pb") not in (None, "", 0))
    pb_pct_ok = sum(1 for x in items if x.get("pb_percentile") not in (None, ""))
    roe_ok = sum(1 for x in items if x.get("roe") not in (None, ""))
    dy_ok = sum(1 for x in items if x.get("yeild") not in (None, ""))
    print(f"coverage: pb={pb_ok}/{len(items)}, pb_percentile={pb_pct_ok}/{len(items)}, roe={roe_ok}/{len(items)}, yeild={dy_ok}/{len(items)}")
    for target in ("SH000300", "SZ399975", "SZ399986", "SZ399989", "NDX", "HKHSTECH", "CSIH30184"):
        hit = next((x for x in items if str(x.get("index_code", "")).upper() == target), None)
        if hit:
            print(
                f"  {target} ({hit.get('name')}): pe={hit.get('pe')}, pe_pct={hit.get('pe_percentile')}, "
                f"pb={hit.get('pb')}, pb_pct={hit.get('pb_percentile')}, roe={hit.get('roe')}, yeild={hit.get('yeild')}"
            )


def probe_csindex() -> None:
    print("\n=== 2. 中证指数官网 (csindex.com.cn) ===")
    candidates = [
        ("indexCsiDsPe (399975 证券公司)", "https://www.csindex.com.cn/csindex-home/perf/indexCsiDsPe?indexCode=399975"),
        ("indexCsiDsPb (399975)", "https://www.csindex.com.cn/csindex-home/perf/indexCsiDsPb?indexCode=399975"),
        ("index-basic-info (399975)", "https://www.csindex.com.cn/csindex-home/indexInfo/index-basic-info/399975"),
        ("index-valuation-data (399975)", "https://www.csindex.com.cn/csindex-home/perf/get-index-valuation?indexCode=399975"),
        ("indexCsiDsPe (000300)", "https://www.csindex.com.cn/csindex-home/perf/indexCsiDsPe?indexCode=000300"),
    ]
    for label, url in candidates:
        status, body = fetch_json(url, "https://www.csindex.com.cn/")
        if isinstance(body, dict):
            data = body.get("data")
            if isinstance(data, list) and data:
                print(f"  {label}: HTTP={status}, code={body.get('code')}, rows={len(data)}, last={data[-1]}")
            elif isinstance(data, dict):
                print(f"  {label}: HTTP={status}, code={body.get('code')}, keys={sorted(data.keys())[:20]}")
            else:
                print(f"  {label}: HTTP={status}, code={body.get('code')}, msg={body.get('msg')}, data={str(data)[:120]}")
        else:
            print(f"  {label}: HTTP={status}, body={str(body)[:120]}")


if __name__ == "__main__":
    probe_danjuan()
    probe_csindex()
