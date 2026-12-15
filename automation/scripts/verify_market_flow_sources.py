# -*- coding: utf-8 -*-
"""探针脚本：验证「每日成交量与真实资金流账本」全部免费数据源的字段、单位与算术口径。

运行方式：
    python automation/scripts/verify_market_flow_sources.py

约定：
- 强制关闭环境代理（trust_env=False），避免本机 7890 代理导致国内源不可达；
- 绝不使用东财 clist；单次探测零重试；
- 自动交叉校验单位与算术等式，任一核心源字段漂移时返回非 0 退出码。
"""

from __future__ import annotations

import io
import json
import re
import sys
import xml.etree.ElementTree as ET
import zipfile
from datetime import date, timedelta

import requests

UA = (
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
    "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
)


def make_session() -> requests.Session:
    s = requests.Session()
    s.trust_env = False
    s.headers.update({"User-Agent": UA})
    return s


def check_sohu_index_turnover(s: requests.Session) -> dict:
    end = date.today().strftime("%Y%m%d")
    start = (date.today() - timedelta(days=400)).strftime("%Y%m%d")
    url = (
        f"https://q.stock.sohu.com/hisHq?code=zs_000001,zs_399001,zs_899050"
        f"&start={start}&end={end}&stat=1&order=D&period=d&rt=json"
    )
    r = s.get(url, headers={"Referer": "https://q.stock.sohu.com/"}, timeout=15)
    r.raise_for_status()
    data = r.json()
    by_code = {item.get("code"): item.get("hq") or [] for item in data}
    sh = by_code.get("zs_000001", [])
    sz = by_code.get("zs_399001", [])
    bj = by_code.get("zs_899050", [])
    assert len(sh) >= 200 and len(sz) >= 200, f"搜狐指数历史不足: sh={len(sh)}, sz={len(sz)}"
    sh_amt_yi = float(sh[0][8]) / 10000.0
    sz_amt_yi = float(sz[0][8]) / 10000.0
    assert 500.0 <= sh_amt_yi <= 50000.0, f"上证成交额量级异常: {sh_amt_yi} 亿"
    assert 500.0 <= sz_amt_yi <= 50000.0, f"深证成交额量级异常: {sz_amt_yi} 亿"
    return {
        "ok": True,
        "sh_days": len(sh),
        "sz_days": len(sz),
        "bj_days": len(bj),
        "latest_date": sh[0][0],
        "latest_total_yi": round(sh_amt_yi + sz_amt_yi, 2),
    }


def check_sse_etf_shares(s: requests.Session) -> dict:
    url = "https://query.sse.com.cn/commonQuery.do"
    r = s.get(
        url,
        params={
            "sqlId": "COMMON_SSE_ZQPZ_ETFZL_XXPL_ETFGM_SEARCH_L",
            "isPagination": "false",
        },
        headers={"Referer": "https://www.sse.com.cn/"},
        timeout=15,
    )
    r.raise_for_status()
    rows = r.json().get("result") or []
    assert len(rows) >= 500, f"上交所 ETF 数量过少: {len(rows)}"
    hs300 = next((x for x in rows if x.get("SEC_CODE") == "510300"), None)
    assert hs300 is not None, "上交所列表缺少 510300"
    vol_wan = float(hs300["TOT_VOL"])
    # 510300 份额通常在百亿~千亿份量级（1e6 ~ 2e7 万份）
    assert 100_000.0 <= vol_wan <= 50_000_000.0, f"510300 TOT_VOL 单位疑似变化: {vol_wan}"
    return {
        "ok": True,
        "count": len(rows),
        "stat_date": hs300.get("STAT_DATE"),
        "sample_510300_yi_units": round(vol_wan / 10000.0, 2),
    }


def check_szse_etf_shares(s: requests.Session) -> dict:
    headers_json = {
        "Referer": "https://www.szse.cn/market/fund/scale/index.html",
        "X-Request-Type": "ajax",
        "X-Requested-With": "XMLHttpRequest",
    }
    meta_resp = s.get(
        "https://www.szse.cn/api/report/ShowReport/data",
        params={"SHOWTYPE": "JSON", "CATALOGID": "1945", "TABKEY": "tab1", "PAGENO": "1", "PAGESIZE": "1"},
        headers=headers_json,
        timeout=15,
    )
    meta_resp.raise_for_status()
    dqgm_col = (meta_resp.json()[0].get("metadata") or {}).get("cols", {}).get("dqgm", "")
    m = re.search(r"(\d{4}-\d{2}-\d{2})", dqgm_col)
    assert m is not None, f"深交所 1945 元数据未提取到披露日期: {dqgm_col}"
    as_of = m.group(1)

    xlsx_resp = s.get(
        "https://www.szse.cn/api/report/ShowReport",
        params={"SHOWTYPE": "xlsx", "CATALOGID": "1945", "TABKEY": "tab1"},
        headers={"Referer": "https://www.szse.cn/market/fund/scale/index.html"},
        timeout=15,
    )
    xlsx_resp.raise_for_status()
    assert xlsx_resp.content[:2] == b"PK", "深交所 1945 XLSX 返回非 ZIP 文件"

    zf = zipfile.ZipFile(io.BytesIO(xlsx_resp.content))
    ns = {"m": "http://schemas.openxmlformats.org/spreadsheetml/2006/main"}
    shared = []
    if "xl/sharedStrings.xml" in zf.namelist():
        root = ET.fromstring(zf.read("xl/sharedStrings.xml"))
        for si in root.findall("m:si", ns):
            shared.append("".join(t.text or "" for t in si.iter("{http://schemas.openxmlformats.org/spreadsheetml/2006/main}t")))
    sheet = ET.fromstring(zf.read("xl/worksheets/sheet1.xml"))
    parsed = []
    for row in sheet.findall(".//m:sheetData/m:row", ns):
        vals = []
        for c in row.findall("m:c", ns):
            t = c.attrib.get("t")
            v = c.find("m:v", ns)
            is_el = c.find("m:is", ns)
            if t == "s" and v is not None:
                vals.append(shared[int(v.text)])
            elif t == "inlineStr" and is_el is not None:
                vals.append("".join(x.text or "" for x in is_el.iter("{http://schemas.openxmlformats.org/spreadsheetml/2006/main}t")))
            elif v is not None:
                vals.append(v.text or "")
            else:
                vals.append("")
        parsed.append(vals)

    assert len(parsed) >= 300, f"深交所 ETF XLSX 行数过少: {len(parsed)}"
    cyb = next((r for r in parsed[1:] if len(r) >= 4 and r[0].strip() == "159915"), None)
    assert cyb is not None, "深交所 XLSX 缺少 159915"
    units = float(cyb[3].replace(",", "").strip())
    assert 1e9 <= units <= 5e11, f"159915 份额单位疑似变化: {units}"
    return {
        "ok": True,
        "count": len(parsed) - 1,
        "as_of": as_of,
        "sample_159915_yi_units": round(units / 1e8, 2),
    }


def check_em_margin_total(s: requests.Session) -> dict:
    url = (
        "https://datacenter-web.eastmoney.com/api/data/v1/get"
        "?reportName=RPTA_RZRQ_LSHJ"
        "&columns=DIM_DATE,RZYE,RZMRE,RZCHE,RZJME,RQYE,RZRQYE"
        "&pageNumber=1&pageSize=10&sortColumns=DIM_DATE&sortTypes=-1"
    )
    r = s.get(url, headers={"Referer": "https://data.eastmoney.com/rzrq/total.html"}, timeout=15)
    r.raise_for_status()
    rows = (r.json().get("result") or {}).get("data") or []
    assert len(rows) >= 5, f"两融汇总返回行数不足: {len(rows)}"
    top = rows[0]
    rzmre, rzche, rzjme = float(top["RZMRE"]), float(top["RZCHE"]), float(top["RZJME"])
    rzye, rqye, rzrqye = float(top["RZYE"]), float(top["RQYE"]), float(top["RZRQYE"])
    assert abs((rzmre - rzche) - rzjme) <= 10.0, f"两融净买入算术不等: {rzmre}-{rzche}!={rzjme}"
    assert abs((rzye + rqye) - rzrqye) <= 10.0, f"两融余额算术不等: {rzye}+{rqye}!={rzrqye}"
    return {
        "ok": True,
        "latest_date": str(top["DIM_DATE"])[:10],
        "rzrqye_yi": round(rzrqye / 1e8, 2),
        "rzjme_yi": round(rzjme / 1e8, 2),
    }


def check_em_southbound(s: requests.Session) -> dict:
    url = (
        "https://datacenter-web.eastmoney.com/api/data/v1/get"
        "?reportName=RPT_MUTUAL_DEAL_HISTORY"
        "&columns=MUTUAL_TYPE,TRADE_DATE,NET_DEAL_AMT,BUY_AMT,SELL_AMT,DEAL_AMT"
        "&pageNumber=1&pageSize=10&sortColumns=TRADE_DATE&sortTypes=-1"
        "&filter=(MUTUAL_TYPE%20in%20(%22002%22,%22004%22))"
    )
    r = s.get(url, headers={"Referer": "https://data.eastmoney.com/hsgt/index.html"}, timeout=15)
    r.raise_for_status()
    rows = (r.json().get("result") or {}).get("data") or []
    assert len(rows) >= 4, f"南向资金返回行数不足: {len(rows)}"
    top = rows[0]
    buy_amt = float(top["BUY_AMT"])
    sell_amt = float(top["SELL_AMT"])
    net_amt = float(top["NET_DEAL_AMT"])
    assert abs((buy_amt - sell_amt) - net_amt) <= 0.1, f"南向净买额算术不等: {buy_amt}-{sell_amt}!={net_amt}"
    return {
        "ok": True,
        "latest_date": str(top["TRADE_DATE"])[:10],
        "sample_type": top["MUTUAL_TYPE"],
        "sample_net_yi_hkd": round(net_amt / 100.0, 2),
    }


def main() -> int:
    s = make_session()
    checks = [
        ("sohu_index_turnover", check_sohu_index_turnover),
        ("sse_etf_shares", check_sse_etf_shares),
        ("szse_etf_shares", check_szse_etf_shares),
        ("em_margin_total", check_em_margin_total),
        ("em_southbound", check_em_southbound),
    ]
    out = {}
    failed = 0
    for name, fn in checks:
        try:
            out[name] = fn(s)
        except Exception as exc:
            failed += 1
            out[name] = {"ok": False, "error": f"{type(exc).__name__}: {exc}"}
    print(json.dumps(out, ensure_ascii=False, indent=2))
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
