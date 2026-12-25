#!/usr/bin/env python3
"""只读探针：验证个股 PE（东财估值分析）、国证指数官网 PE（cnindex）、日经 225 官方 PER（indexes.nikkei.co.jp）三大免费数据源可用性与字段格式。"""

import re
import sys
import time
import requests

UA = (
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
    "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
)


def make_session() -> requests.Session:
    s = requests.Session()
    # 严禁复用系统代理 7890（会导致国内财经域名握手超时/被拒）
    s.trust_env = False
    return s


def check_eastmoney_stock_pe(sess: requests.Session) -> bool:
    print("[1/3] Eastmoney StockValuationClient (RPT_VALUEANALYSIS_DET)")
    ok = True
    for code, name in [("600519", "贵州茅台"), ("002475", "立讯精密"), ("688981", "中芯国际"), ("920982", "锦波生物")]:
        t0 = time.time()
        url = (
            "https://datacenter-web.eastmoney.com/api/data/v1/get"
            "?reportName=RPT_VALUEANALYSIS_DET"
            "&columns=SECURITY_CODE,TRADE_DATE,PE_TTM,PB_MRQ,CLOSE_PRICE"
            "&pageSize=5000&pageNumber=1&sortColumns=TRADE_DATE&sortTypes=-1"
            f"&filter=(SECURITY_CODE={code})&source=WEB&client=WEB"
        )
        r = sess.get(url, headers={"User-Agent": UA, "Referer": "https://data.eastmoney.com/"}, timeout=15)
        rows = ((r.json().get("result") or {}).get("data") or []) if r.status_code == 200 else []
        pos = [x for x in rows if x.get("PE_TTM") and float(x["PE_TTM"]) > 0]
        print(f"  {code} {name}: HTTP {r.status_code} ({time.time()-t0:.2f}s) rows={len(rows)} pos_pe={len(pos)}")
        if r.status_code != 200 or len(pos) < 100:
            ok = False
    return ok


def check_cnindex_catalog(sess: requests.Session) -> bool:
    print("[2/3] CNIndex official catalog (www.cnindex.com.cn)")
    hdr = {"User-Agent": UA, "Referer": "https://www.cnindex.com.cn/module/index-series.html?act_menu=1"}
    r_day = sess.get("https://www.cnindex.com.cn/index/queryDay", headers=hdr, timeout=15)
    r_list = sess.get("https://www.cnindex.com.cn/index/indexList?channelCode=-1&rows=2000&pageNum=1", headers=hdr, timeout=15)
    rows = ((r_list.json().get("data") or {}).get("rows") or []) if r_list.status_code == 200 else []
    by_code = {str(x.get("indexcode") or "").upper(): x for x in rows}
    print(f"  queryDay={r_day.json().get('data')} total_indices={len(by_code)}")
    ok = r_list.status_code == 200 and len(by_code) >= 1000
    for code, name in [("980022", "国证机器人产业"), ("980017", "国证半导体芯片"), ("399673", "创业板50"), ("980092", "国证自由现金流")]:
        it = by_code.get(code)
        pe = it.get("peDynamic") if it else None
        pb = it.get("pb") if it else None
        print(f"  {code} {name}: peDynamic={pe} pb={pb}")
        if not pe or float(pe) <= 0:
            ok = False
    return ok


def check_nikkei_per(sess: requests.Session) -> bool:
    print("[3/3] Nikkei 225 official PER (indexes.nikkei.co.jp)")
    hdr = {"User-Agent": UA, "Referer": "https://indexes.nikkei.co.jp/en/nkave/archives/data?list=per"}
    ok = True
    for y, m in [(2026, 12), (2020, 6), (2016, 1)]:
        r = sess.get(f"https://indexes.nikkei.co.jp/en/nkave/statistics/dataload?list=per&year={y}&month={m}", headers=hdr, timeout=15)
        trs = re.findall(r"<tr[^>]*>(.*?)</tr>", r.text, re.S | re.I)
        valid = 0
        for tr in trs:
            cells = [re.sub(r"<[^>]+>", "", c).strip() for c in re.findall(r"<t[hd][^>]*>(.*?)</t[hd]>", tr, re.S | re.I)]
            if len(cells) >= 3 and re.match(r"^[A-Z][a-z]{2}/\d{1,2}/\d{4}$", cells[0]):
                valid += 1
        print(f"  N225 {y}-{m:02d}: HTTP {r.status_code} daily_rows={valid}")
        if r.status_code != 200 or valid < 10:
            ok = False
    return ok


def main() -> int:
    sess = make_session()
    results = [
        check_eastmoney_stock_pe(sess),
        check_cnindex_catalog(sess),
        check_nikkei_per(sess),
    ]
    print("\nSUMMARY:", "ALL PASS" if all(results) else f"PARTIAL ({results})")
    return 0 if all(results) else 1


if __name__ == "__main__":
    sys.exit(main())
