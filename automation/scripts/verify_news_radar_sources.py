# -*- coding: utf-8 -*-
"""实时资讯雷达新信源（华尔街见闻科技/美股、财联社电报、科技产业 RSS）只读探针校验脚本。

遵守项目约定：
- 显式禁用系统代理（trust_env=False），模拟生产/国内直连网络环境；
- 只读不落库、不自动重试；
- 输出每个源的 HTTP 状态码、返回条数、样例标题与关键字段解析结果。
"""

from __future__ import annotations

import json
import re
import sys
import time
import xml.etree.ElementTree as ET
from datetime import datetime, timezone, timedelta

import requests

if hasattr(sys.stdout, "reconfigure"):
    sys.stdout.reconfigure(encoding="utf-8", errors="replace")

UA = (
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
    "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
)
BJ = timezone(timedelta(hours=8))


def probe_cls_ssr(s: requests.Session) -> dict:
    try:
        r = s.get("https://www.cls.cn/telegraph", headers={"User-Agent": UA}, timeout=8)
        info: dict = {"status": r.status_code, "bytes": len(r.content)}
        m = re.search(r'<script id="__NEXT_DATA__" type="application/json">(.*?)</script>', r.text, re.DOTALL)
        if not m:
            info["has_next_data"] = False
            return info
        nd = json.loads(m.group(1))
        props = nd.get("props") or {}
        st = props.get("initialState") or {}
        info["props_keys"] = list(props.keys())
        info["state_keys"] = list(st.keys())
        # 递归找包含 telegraph / roll_data / list 的列表
        found = []

        def walk(obj, path=""):
            if isinstance(obj, dict):
                for k, v in obj.items():
                    walk(v, f"{path}.{k}" if path else k)
            elif isinstance(obj, list) and len(obj) >= 3 and isinstance(obj[0], dict):
                if any(k in obj[0] for k in ("content", "brief", "title", "ctime")):
                    found.append((path, len(obj), list(obj[0].keys())[:10], obj[0]))

        walk(nd)
        info["candidate_lists"] = [
            {
                "path": p,
                "count": c,
                "keys": ks,
                "sample_title": (first.get("title") or first.get("brief") or first.get("content") or "")[:70],
                "level": first.get("level"),
            }
            for p, c, ks, first in found[:5]
        ]
        return info
    except Exception as exc:
        return {"error": f"{type(exc).__name__}: {exc}"}


def probe_wscn(s: requests.Session) -> dict:
    out = {}
    for ch in ("a-stock-channel", "global-channel", "tech-channel", "us-stock-channel", "hk-stock-channel"):
        try:
            r = s.get(
                f"https://api-one-wscn.awtmt.com/apiv1/content/lives?channel={ch}&limit=15",
                headers={"User-Agent": UA, "Referer": "https://wallstreetcn.com/live/global"},
                timeout=8,
            )
            d = r.json() if r.status_code == 200 else {}
            items = ((d.get("data") or {}).get("items")) or []
            samples = []
            for it in items[:5]:
                dt = datetime.fromtimestamp(int(it.get("display_time") or 0), BJ).strftime("%m-%d %H:%M") if it.get("display_time") else ""
                samples.append({
                    "time": dt,
                    "score": it.get("score"),
                    "title": (it.get("title") or it.get("content_text") or "").replace("\n", " ")[:75],
                })
            out[ch] = {"status": r.status_code, "count": len(items), "samples": samples}
        except Exception as exc:
            out[ch] = {"error": f"{type(exc).__name__}: {exc}"}
    return out


def probe_em_7x24(s: requests.Session) -> dict:
    out = {}
    ts = int(time.time() * 1000)
    for col in (101, 102, 103, 104, 105):
        try:
            r = s.get(
                f"https://np-weblist.eastmoney.com/comm/web/getFastNewsList?client=web&biz=web_724&fastColumn={col}&sortEnd=&pageSize=5&req_trace={ts}",
                headers={"User-Agent": UA, "Referer": "https://kuaixun.eastmoney.com/"},
                timeout=8,
            )
            d = r.json() if r.status_code == 200 else {}
            items = ((d.get("data") or {}).get("fastNewsList")) or []
            out[str(col)] = {
                "status": r.status_code,
                "count": len(items),
                "sample": items[0].get("title", "")[:65] if items else "",
            }
        except Exception as exc:
            out[str(col)] = {"error": f"{type(exc).__name__}: {exc}"}
    return out


def probe_rss(s: requests.Session, url: str) -> dict:
    try:
        r = s.get(
            url,
            headers={
                "User-Agent": UA,
                "Accept": "application/rss+xml, application/atom+xml, application/xml, text/xml, */*",
            },
            timeout=10,
        )
        info: dict = {"status": r.status_code, "bytes": len(r.content)}
        if r.status_code == 200:
            text = r.content.decode("utf-8", errors="replace").lstrip("\ufeff \t\r\n")
            root = ET.fromstring(text)
            items = root.findall(".//item")
            info["count"] = len(items)
            info["samples"] = [
                {
                    "title": (it.findtext("title") or "").strip()[:75],
                    "pubDate": (it.findtext("pubDate") or "").strip(),
                    "link": (it.findtext("link") or "").strip()[:80],
                }
                for it in items[:3]
            ]
        return info
    except Exception as exc:
        return {"error": f"{type(exc).__name__}: {exc}"}


def probe_sina_tech_and_company(s: requests.Session) -> dict:
    out = {}
    for tid, label in ((2, "行业"), (3, "公司"), (4, "数据"), (9, "宏观"), (10, "A股"), (102, "国际")):
        try:
            r = s.get(
                f"https://zhibo.sina.com.cn/api/zhibo/feed?page=1&page_size=5&zhibo_id=152&tag_id={tid}&dire=f&dpc=1",
                headers={"User-Agent": UA, "Referer": "https://finance.sina.com.cn/7x24/"},
                timeout=8,
            )
            d = r.json() if r.status_code == 200 else {}
            items = (((d.get("result") or {}).get("data") or {}).get("feed") or {}).get("list") or []
            out[f"{tid}_{label}"] = {
                "status": r.status_code,
                "count": len(items),
                "sample": (items[0].get("rich_text") or "").replace("\n", " ")[:65] if items else "",
            }
        except Exception as exc:
            out[f"{tid}_{label}"] = {"error": f"{type(exc).__name__}: {exc}"}
    return out


def main() -> int:
    s = requests.Session()
    s.trust_env = False
    report = {
        "cls_ssr": probe_cls_ssr(s),
        "wscn": probe_wscn(s),
        "em_7x24": probe_em_7x24(s),
        "sina_7x24": probe_sina_tech_and_company(s),
        "qbitai_rss": probe_rss(s, "https://www.qbitai.com/feed"),
        "ithome_rss": probe_rss(s, "https://www.ithome.com/rss/"),
    }
    print(json.dumps(report, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
