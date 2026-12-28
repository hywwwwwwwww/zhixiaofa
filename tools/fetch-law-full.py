#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
官网全文提取与比对工具（Playwright + 阅读器文本接口）。

原理（2026-12 实测）：
  1. 国家法律法规数据库 www.flk.npc.gov.cn 的详情页正文由阅读器 iframe
     （flkofd.npc.gov.cn）渲染；阅读器把 OFD 按页转成字符级 JSON 返回：
       GET https://flkofd.npc.gov.cn/reader/text?file=<double-encoded URL>&...&_i=<页码>
     返回 areas[].lines[].chars[].char，拼起来就是该页文字（无需登录）。
  2. 直接用 Python 请求 flk 会被官网 WAF（JS 挑战）拦住，所以用真实浏览器上下文：
     打开详情页 → 等阅读器 iframe 发出第一个 /reader/text 请求（拿到带签名的 URL 模板）
     → 在 iframe 内逐页 fetch 同一接口 → 按行拼文本 → 按「第X条」切分。
  3. 与库里 law_article 的正文按「法律名 + 条号」比对（默认只比对、不写库）。

用法：
  python tools/fetch-law-full.py                          # 全量抓取 + 比对（不写库）
  python tools/fetch-law-full.py --law 中华人民共和国劳动合同法
  python tools/fetch-law-full.py --out backup/law_fetch_result.json
  python tools/fetch-law-full.py --use-cache backup/law_fetch_result.json           # 不抓官网，仅比对
  python tools/fetch-law-full.py --use-cache backup/law_fetch_result.json --apply   # 备份后回填官网更完整的条文
  python tools/fetch-law-full.py --targets backup/law_labor_targets.json --out backup/law_fetch_all.json
    说明：--targets 直接按清单里的 bbbs 打开详情页（跳过搜索），适合批量抓劳动相关法规全文。
          结果中每部含 effective_date（从详情接口响应捕获）。
    说明：--apply 只更新「规范化后不同、且官网文本不短于库内」的 common 条文，只动 content/updated_at；
          写库前整表备份到 law_article_bak_fetch，正文以 UNHEX 十六进制传参避免转义问题；
          默认只回填官网更完整的（如手工摘要 → 官网全文），库内更长的会跳过（加 --force 才覆盖）。
"""
import argparse
import difflib
import json
import os
import re
import shutil
import subprocess
import sys
import time
import urllib.parse

try:
    sys.stdout.reconfigure(encoding='utf-8', errors='replace')
except Exception:
    pass

ARTICLE_RE = re.compile(r'第[一二三四五六七八九十百千零〇两]+条')
CHAPTER_RE = re.compile(r'^(第[一二三四五六七八九十百千零〇两]+(?:分编|编|章|节))\s*(.*)$')
PAGE_NOISE = re.compile(r'^[\s\-—－_·]*\d+[\s\-—－_·]*$')

SEARCH_JS = """async (name) => {
  const body = {searchRange:1, sxrq:[], gbrq:[], sxx:[], searchType:2, xgzlSearch:false,
                searchContent:name, pageSize:100};
  const r = await fetch('/law-search/search/list', {method:'POST',
        headers:{'Content-Type':'application/json;charset=utf-8'}, body: JSON.stringify(body)});
  return await r.text();
}"""


# ------------------------------------------------------------------ 数据库（只读）

def find_mysql():
    cands = [shutil.which('mysql'),
             r'C:\Program Files\MySQL\MySQL Server 8.0\bin\mysql.exe',
             r'D:\Program Files\MySQL\MySQL Server 8.0\bin\mysql.exe']
    for c in cands:
        if c and os.path.isfile(c):
            return c
    raise SystemExit('找不到 mysql 命令行客户端，可用 --mysql 指定路径')


def load_db_conf(path):
    raw = open(path, 'rb').read().decode('latin-1')  # 只取 ASCII 值，规避文件编码混杂
    g = lambda k: re.search(r'%s\s*=\s*(\S+)' % k, raw).group(1)
    m = re.search(r'//([^:/]+):(\d+)/([^?]+)', g('jdbc.url'))
    return dict(host=m.group(1), port=m.group(2), db=m.group(3),
                user=g('jdbc.username'), pwd=g('jdbc.password'))


def mysql_query(conf, sql):
    args = [conf['mysql'], '-h', conf['host'], '-P', conf['port'], '-u', conf['user'],
            '-p' + conf['pwd'], '--default-character-set=utf8mb4', '-N', '-B', conf['db'], '-e', sql]
    p = subprocess.run(args, capture_output=True, timeout=180)
    err = '\n'.join(l for l in p.stderr.decode('utf-8', 'replace').split('\n')
                    if 'Using a password' not in l).strip()
    if err and 'ERROR' in err:
        raise RuntimeError(err)
    return p.stdout.decode('utf-8', 'replace')


def db_law_names(conf):
    out = mysql_query(conf, 'SELECT DISTINCT law_name FROM law_article ORDER BY law_name;')
    return [x.strip() for x in out.splitlines() if x.strip()]


def db_articles(conf, law):
    sql = ("SET SESSION group_concat_max_len=67108864;"
           "SELECT JSON_ARRAYAGG(JSON_OBJECT('no', article_no, 'content', COALESCE(content,''))) "
           "FROM law_article WHERE law_name='%s';" % law.replace("'", "''"))
    out = mysql_query(conf, sql)
    for line in reversed(out.splitlines()):
        line = line.strip()
        if line.startswith('['):
            return {r['no']: r['content'] for r in json.loads(line)}
    return {}


# ------------------------------------------------------------------ 官网提取

def clean_title(t):
    return (re.sub(r'<[^>]+>', '', t or '')
            .replace('《', '').replace('》', '')
            .replace('（', '').replace('）', '')).strip()


def locate_bbbs(page, law_name):
    # 搜索接口按相关性返回前 100 条：全名当关键词常被同前缀法规淹没，按候选词依次试
    cands = [law_name]
    short = law_name.replace('中华人民共和国', '')
    if short != law_name:
        cands.append(short)
    stripped = re.sub(r'(暂行)?(规定|条例|办法|细则)$', '', short)
    if stripped and stripped not in cands:
        cands.append(stripped)
    last_err = None
    for kw in cands:
        raw = page.evaluate(SEARCH_JS, kw)
        try:
            d = json.loads(raw)
        except Exception:
            last_err = '搜索接口非 JSON 响应（可能触发官网校验页）'
            continue
        rows = d.get('rows') or []
        for r in rows:
            if clean_title(r.get('title')) == law_name:
                return r.get('bbbs'), None
        last_err = '未精确匹配到（关键词 %s 返回 %d 条）' % (kw, len(rows))
        page.wait_for_timeout(500)
    return None, last_err


def extract_law(context, law_name, log):
    """打开详情页并逐页取阅读器文本。返回 {bbbs, pages, page_lines} 或 {error}"""
    page = context.new_page()
    text_reqs = []
    page.on('request', lambda r: text_reqs.append(r.url) if 'flkofd.npc.gov.cn/reader/text' in r.url else None)
    try:
        page.goto('https://flk.npc.gov.cn/', wait_until='domcontentloaded', timeout=60000)
        page.wait_for_timeout(3000)
        bbbs, err = locate_bbbs(page, law_name)
        if not bbbs:
            return {'error': err or '未找到法规'}
        detail = 'https://flk.npc.gov.cn/detail?title=%s&id=%s' % (
            urllib.parse.quote(law_name), bbbs)
        text_reqs.clear()
        page.goto(detail, wait_until='domcontentloaded', timeout=60000)
        t0 = time.time()
        while time.time() - t0 < 60 and not text_reqs:
            page.wait_for_timeout(500)
        if not text_reqs:
            frs = [f.url[:120] for f in page.frames]
            snippet = ''
            try:
                snippet = page.inner_text('body')[:200].replace('\n', ' ')
            except Exception:
                pass
            return {'error': '未捕获到阅读器文本请求', 'url': page.url,
                    'title': page.title(), 'frames': frs, 'snippet': snippet}
        fr = None
        for _ in range(30):
            fr = next((f for f in page.frames if 'flkofd.npc.gov.cn' in (f.url or '')), None)
            if fr:
                break
            page.wait_for_timeout(300)
        if not fr:
            return {'error': '未找到阅读器 iframe'}
        # 页码：DOM 里形如 1/27
        pages = 0
        for _ in range(40):
            try:
                txt = fr.evaluate("() => (document.body.innerText || '').slice(0, 300)")
                m = re.search(r'\b1\s*/\s*(\d+)', txt or '')
                if m:
                    pages = int(m.group(1))
                    break
            except Exception:
                pass
            page.wait_for_timeout(500)

        us = urllib.parse.urlsplit(text_reqs[0])
        page_lines = []
        got = 0
        max_pages = pages if pages else 300
        for i in range(max_pages):
            q = us.query
            if re.search(r'(^|&)_i=\d+', q):
                q = re.sub(r'(^|&)_i=\d+', lambda m: m.group(1) + '_i=' + str(i), q)
            else:
                q += '&_i=%d' % i
            q = re.sub(r'(^|&)_=\d+', lambda m: m.group(1) + '_=' + str(int(time.time() * 1000)), q)
            rel = us.path + '?' + q
            try:
                raw = fr.evaluate("async (u) => { const r = await fetch(u); return await r.text(); }", rel)
                doc = json.loads(raw)
            except Exception as e:
                log('   第 %d 页读取失败: %s' % (i, str(e)[:80]))
                break
            if not isinstance(doc, dict) or 'areas' not in doc:
                break
            lines = []
            for a in doc.get('areas') or []:
                for ln in a.get('lines') or []:
                    s = ''.join((c.get('char') or '') for c in (ln.get('chars') or [])).strip()
                    if s:
                        lines.append(s)
            page_lines.append(lines)
            got += 1
            page.wait_for_timeout(110)
            if pages and i + 1 >= pages:
                break
        return {'bbbs': bbbs, 'pages': got, 'page_lines': page_lines}
    finally:
        try:
            page.close()
        except Exception:
            pass


def extract_by_bbbs(context, law_name, bbbs, log):
    """按清单里的 bbbs 直接打开详情页并逐页提取（跳过搜索，省请求）。返回同 extract_law + effective_date。"""
    page = context.new_page()
    text_reqs = []
    page.on('request', lambda r: text_reqs.append(r.url) if 'flkofd.npc.gov.cn/reader/text' in r.url else None)
    eff = [None]

    def on_resp(r):
        if eff[0] is None and 'flfgDetails' in r.url:
            try:
                eff[0] = (r.json().get('data') or {}).get('sxrq')
            except Exception:
                pass
    page.on('response', on_resp)
    try:
        detail = 'https://flk.npc.gov.cn/detail?title=%s&id=%s' % (
            urllib.parse.quote(law_name), urllib.parse.quote(bbbs))
        page.goto(detail, wait_until='domcontentloaded', timeout=60000)
        t0 = time.time()
        while time.time() - t0 < 60 and not text_reqs:
            page.wait_for_timeout(500)
        if not text_reqs:
            return {'error': '未捕获到阅读器文本请求', 'url': page.url}
        fr = None
        for _ in range(30):
            fr = next((f for f in page.frames if 'flkofd.npc.gov.cn' in (f.url or '')), None)
            if fr:
                break
            page.wait_for_timeout(300)
        if not fr:
            return {'error': '未找到阅读器 iframe'}
        pages = 0
        for _ in range(40):
            try:
                txt = fr.evaluate("() => (document.body.innerText || '').slice(0, 300)")
                m = re.search(r'\b1\s*/\s*(\d+)', txt or '')
                if m:
                    pages = int(m.group(1))
                    break
            except Exception:
                pass
            page.wait_for_timeout(500)
        us = urllib.parse.urlsplit(text_reqs[0])
        page_lines = []
        got = 0
        max_pages = pages if pages else 300
        for i in range(max_pages):
            q = us.query
            if re.search(r'(^|&)_i=\d+', q):
                q = re.sub(r'(^|&)_i=\d+', lambda m: m.group(1) + '_i=' + str(i), q)
            else:
                q += '&_i=%d' % i
            q = re.sub(r'(^|&)_=\d+', lambda m: m.group(1) + '_=' + str(int(time.time() * 1000)), q)
            rel = us.path + '?' + q
            try:
                raw = fr.evaluate("async (u) => { const r = await fetch(u); return await r.text(); }", rel)
                doc = json.loads(raw)
            except Exception as e:
                log('   第 %d 页读取失败: %s' % (i, str(e)[:80]))
                break
            if not isinstance(doc, dict) or 'areas' not in doc:
                break
            lines = []
            for a in doc.get('areas') or []:
                for ln in a.get('lines') or []:
                    s = ''.join((c.get('char') or '') for c in (ln.get('chars') or [])).strip()
                    if s:
                        lines.append(s)
            page_lines.append(lines)
            got += 1
            page.wait_for_timeout(110)
            if pages and i + 1 >= pages:
                break
        return {'bbbs': bbbs, 'pages': got, 'page_lines': page_lines, 'effective_date': eff[0]}
    finally:
        try:
            page.close()
        except Exception:
            pass


# ------------------------------------------------------------------ 文本切分 / 比对

def split_articles(page_lines, law_name):
    """把逐页行序列按「第X条」切成 {条号: 正文}；目录里的空条目自动被正文覆盖"""
    arts, chapters = {}, {}
    cur_no, cur_chapter, buf = None, None, []

    def flush():
        nonlocal cur_no, buf
        if cur_no:
            txt = ''.join(buf).strip()
            if len(txt) > len(arts.get(cur_no, '')):
                arts[cur_no] = txt
                chapters[cur_no] = cur_chapter
        cur_no, buf = None, []

    for lines in page_lines:
        for raw in lines:
            line = raw.strip()
            if not line:
                continue
            if PAGE_NOISE.match(line):
                continue
            lite = line.replace('《', '').replace('》', '').replace(' ', '')
            if lite == law_name:
                continue
            mc = CHAPTER_RE.match(line)
            if mc and len(line) <= 30:
                flush()
                cur_chapter = line
                continue
            ma = re.match(r'^(第[一二三四五六七八九十百千零〇两]+条)\s*(.*)$', line)
            if ma:
                no, rest = ma.group(1), ma.group(2).strip()
                if len(ARTICLE_RE.findall(line)) >= 2 and len(rest) <= 6:
                    continue  # 目录行（一行多个条号且无正文）
                n = cn_num(no)
                cur_n = cn_num(cur_no) if cur_no else 0
                # 只有「无当前条 / 正好是下一号 / 目录→正文重开（回到第一条且当前条无内容）」才算新条文；
                # 否则是正文里以条号开头的引用行（如「第三十九条和第四十条规定的情形…」
                # 或「第四十七条规定的经济补偿标准…」），必须拼回当前条文，不能误切。
                new_article = (cur_no is None) or (n == cur_n + 1) \
                    or (n == 1 and cur_n > 1 and not ''.join(buf).strip())
                if new_article:
                    flush()
                    cur_no = no
                    buf = [rest] if rest else []
                elif cur_no:
                    buf.append(line)
                continue
            if cur_no:
                buf.append(line)
    flush()
    return arts, chapters


def norm_cmp(s):
    # 库文本里的换行有的是字面量 \n（反斜杠+n 两字符），比较前一并视作空白
    s = (s or '').replace('\\n', ' ').replace('\\r', ' ').replace('\\t', ' ')
    return re.sub(r'\s+', '', s.replace('\u3000', ' ').replace('\xa0', ' ').replace('\ufeff', ''))


# 以下 7 条在库里是手工精编的摘要版，用官网全文回填时按官方文档版式补「款间换行」。
# 每个值是该款开头的句子前缀（在它前面的句号处断行）；分项「（一）…」的换行由通用规则处理。
PARA_BREAKS = {
    ('中华人民共和国劳动争议调解仲裁法', '第二十七条'):
        ['前款规定的仲裁时效', '因不可抗力或者有其他正当理由', '劳动关系存续期间因拖欠劳动报酬'],
    ('中华人民共和国劳动合同法', '第十九条'):
        ['同一用人单位与同一劳动者', '以完成一定工作任务为期限', '试用期包含在劳动合同期限内'],
    ('中华人民共和国劳动合同法', '第二十三条'):
        ['对负有保密义务的劳动者'],
    ('中华人民共和国劳动合同法', '第三十八条'):
        ['用人单位以暴力、威胁或者非法限制'],
    ('中华人民共和国劳动合同法', '第四十七条'):
        ['劳动者月工资高于', '本条所称月工资'],
    ('中华人民共和国社会保险法', '第五十八条'):
        ['自愿参加社会保险', '国家建立全国统一的'],
}


def format_official(law, no, text):
    """官网提取文本 → 贴近官方文档导入版的排版：分项另起一行、款间换行（\\r\\n）"""
    s = ' '.join((text or '').split())          # 规整空白
    s = re.sub(r'(?<=[：；])(（[一二三四五六七八九十百]+）)', r'\r\n\1', s)  # 分项前换行
    for brk in PARA_BREAKS.get((law, no), []):  # 指定款首前换行
        s = s.replace('。' + brk, '。\r\n' + brk)
    return s


def mysql_exec(conf, sql_text):
    """通过 stdin 执行一段 SQL（正文用 UNHEX 十六进制传入，避开引号/换行/命令行长度问题）"""
    args = [conf['mysql'], '-h', conf['host'], '-P', conf['port'], '-u', conf['user'],
            '-p' + conf['pwd'], '--default-character-set=utf8mb4', conf['db']]
    p = subprocess.run(args, input=sql_text.encode('utf-8'), capture_output=True, timeout=180)
    err = '\n'.join(l for l in p.stderr.decode('utf-8', 'replace').split('\n')
                    if 'Using a password' not in l).strip()
    if err and 'ERROR' in err:
        raise RuntimeError(err)
    return p.stdout.decode('utf-8', 'replace')


def compare_law(arts, db):
    """返回 (common, only_f, only_d, same, diffs, sims)；diffs 元素 (条号, 相似度, 库长, 提取长)"""
    common = sorted(set(arts) & set(db), key=cn_num)
    only_f = sorted(set(arts) - set(db), key=cn_num)
    only_d = sorted(set(db) - set(arts), key=cn_num)
    same, diffs, sims = [], [], []
    for no in common:
        fa, da = norm_cmp(arts[no]), norm_cmp(db[no])
        if fa == da:
            same.append(no)
        else:
            r = difflib.SequenceMatcher(None, da, fa).ratio()
            sims.append(r)
            diffs.append((no, round(r, 3), len(da), len(fa)))
    return common, only_f, only_d, same, diffs, sims


def cached_mode(a, conf):
    """--use-cache：不抓官网，直接拿上次提取结果与库比对；--apply 时回填官网更完整的条文"""
    result = json.load(open(a.use_cache, encoding='utf-8'))
    if a.law:
        result = {k: v for k, v in result.items() if k in a.law}
    print('从缓存加载提取结果: %s（%d 部）' % (a.use_cache, len(result)))
    print('\n================ 与库内正文比对 ================')
    pending = []
    ok = total_diff = 0
    for law, item in result.items():
        if not item or item.get('error'):
            print('✗ %s: %s' % (law, (item or {}).get('error')))
            continue
        arts = item.get('articles') or {}
        db = db_articles(conf, law)
        common, only_f, only_d, same, diffs, sims = compare_law(arts, db)
        print('%-20s 提取 %3d 条 | 库 %3d 条 | 对齐 %3d | 一致 %3d | 差异 %d%s' % (
            law, len(arts), len(db), len(common), len(same), len(diffs),
            ('，平均相似度 %.4f' % (sum(sims) / len(sims))) if sims else ''))
        if only_f:
            print('   提取有/库无: %s' % '、'.join(only_f[:8]))
        if only_d:
            print('   库有/提取无: %s' % '、'.join(only_d[:8]))
        ok += len(same)
        total_diff += len(diffs)
        for no, r, old_len, new_len in diffs:
            if not a.apply:
                continue
            if a.force or new_len >= old_len:
                pending.append((law, no, old_len, arts[no]))
            else:
                print('   · 跳过 %s %s：库内正文更长（%d > %d），加 --force 才覆盖' % (law, no, old_len, new_len))
    print('合计：一致 %d 条，差异 %d 条' % (ok, total_diff))
    if not a.apply:
        print('（比对模式，未写库；确认后加 --apply 回填官网更完整的条文）')
        return
    if not pending:
        print('没有需要回填的条文。')
        return

    print('\n准备回填 %d 条（先备份整表到 law_article_bak_fetch）...' % len(pending))
    mysql_query(conf, 'DROP TABLE IF EXISTS law_article_bak_fetch;')
    mysql_query(conf, 'CREATE TABLE law_article_bak_fetch AS SELECT * FROM law_article;')
    stmts = []
    for law, no, old_len, txt in pending:
        fmt = format_official(law, no, txt)
        hx = fmt.encode('utf-8').hex()
        stmts.append("UPDATE law_article SET content=CONVERT(UNHEX('%s') USING utf8mb4), "
                     "updated_at=NOW() WHERE law_name='%s' AND article_no='%s' LIMIT 1;"
                     % (hx, law.replace("'", "''"), no.replace("'", "''")))
        print('   ↻ %s %s：%d → %d 字%s' % (
            law, no, old_len, len(norm_cmp(fmt)),
            ('，%d 处换行' % fmt.count('\r\n')) if '\r\n' in fmt else ''))
    mysql_exec(conf, '\n'.join(stmts) + '\n')
    print('已回填 %d 条，原表备份在 law_article_bak_fetch。' % len(pending))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--law', action='append', help='只跑指定法规（可重复）')
    ap.add_argument('--targets', default=None, help='目标清单 JSON（title -> {bbbs, category}）：直接按 bbbs 打开详情页，跳过搜索')
    ap.add_argument('--out', default='backup/law_fetch_result.json')
    ap.add_argument('--use-cache', default=None, help='不抓官网，直接读已有提取结果 JSON 做比对/回填')
    ap.add_argument('--apply', action='store_true', help='把官网更完整的差异条文回填 law_article.content（先自动备份）')
    ap.add_argument('--force', action='store_true', help='--apply 时库内正文更长也覆盖')
    ap.add_argument('--mysql', default=None)
    ap.add_argument('--db-config', default='src/main/resources/db.properties')
    ap.add_argument('--slow', type=float, default=1.5, help='两部法规之间的间隔秒数')
    ap.add_argument('--keep-open', action='store_true', help='结束后不关闭浏览器（调试）')
    a = ap.parse_args()
    if a.apply and not a.use_cache:
        raise SystemExit('--apply 需与 --use-cache 搭配使用（先抓取保存结果，再离线回填）')

    conf = load_db_conf(a.db_config)
    conf['mysql'] = a.mysql or find_mysql()
    if a.use_cache:
        cached_mode(a, conf)
        return
    tmap = None
    if a.targets:
        tmap = json.load(open(a.targets, encoding='utf-8'))
        if a.law:
            tmap = {k: v for k, v in tmap.items() if k in a.law}
        laws = list(tmap.keys())
    else:
        laws = a.law or db_law_names(conf)
    print('待处理 %d 部法规%s' % (len(laws), '（targets 清单，按 bbbs 直达）' if tmap else ''))

    from playwright.sync_api import sync_playwright

    result, report = {}, []
    with sync_playwright() as p:
        browser = p.chromium.launch(args=['--no-proxy-server'], headless=True)
        ctx = browser.new_context(viewport={'width': 1440, 'height': 900})
        if tmap:
            # 先访问首页过一次官网风控（拿 cookie），随后详情页共用同一 context
            boot = ctx.new_page()
            try:
                boot.goto('https://flk.npc.gov.cn/', wait_until='domcontentloaded', timeout=60000)
                boot.wait_for_timeout(3000)
            except Exception:
                pass
            boot.close()
        for idx, law in enumerate(laws, 1):
            t0 = time.time()
            print('\n[%d/%d] %s' % (idx, len(laws), law))
            data = {}
            for attempt in (1, 2):
                try:
                    data = extract_by_bbbs(ctx, law, tmap[law].get('bbbs', ''), print) if tmap \
                        else extract_law(ctx, law, print)
                except Exception as e:
                    data = {'error': '%s: %s' % (type(e).__name__, str(e)[:120])}
                if not data.get('error'):
                    break
                if attempt == 1:
                    print('   ✗ 第 1 次: %s——8 秒后重试' % data['error'])
                    time.sleep(8)
            if data.get('error'):
                print('   ✗ %s' % data['error'])
                for k in ('title', 'url', 'frames', 'snippet'):
                    if data.get(k):
                        print('     %s: %s' % (k, data[k]))
                result[law] = {'error': data['error']}
                report.append((law, None, None))
                continue
            arts, chapters = split_articles(data['page_lines'], law)
            db = db_articles(conf, law)

            common = sorted(set(arts) & set(db), key=lambda x: cn_num(x))
            only_f = sorted(set(arts) - set(db), key=lambda x: cn_num(x))
            only_d = sorted(set(db) - set(arts), key=lambda x: cn_num(x))
            same, sims, diffs = [], [], []
            for no in common:
                fa, da = norm_cmp(arts[no]), norm_cmp(db[no])
                if fa == da:
                    same.append(no)
                else:
                    r = difflib.SequenceMatcher(None, da, fa).ratio()
                    sims.append(r)
                    if len(diffs) < 10:
                        diffs.append((no, round(r, 3), len(da), len(fa)))
            print('   页数 %d | 提取条文 %d 条 | 库中 %d 条 | 条号对齐 %d 条' % (
                data['pages'], len(arts), len(db), len(common)))
            print('   正文完全一致 %d 条%s，有差异 %d 条' % (
                len(same),
                ('，平均相似度 %.4f' % (sum(sims) / len(sims))) if sims else '',
                len(sims)))
            if only_f:
                print('   提取有/库无: %s' % '、'.join(only_f[:8]))
            if only_d:
                print('   库有/提取无: %s' % '、'.join(only_d[:8]))
            if diffs:
                print('   差异示例（条号, 相似度, 库长度, 提取长度）: %s' % diffs)
                no0 = diffs[0][0]
                print('   库  :', db[no0][:90].replace('\n', ' '))
                print('   提取:', arts[no0][:90].replace('\n', ' '))
            print('   耗时 %.1fs' % (time.time() - t0))

            item = {'bbbs': data['bbbs'], 'pages': data['pages'],
                    'count': len(arts), 'articles': arts, 'chapters': chapters}
            if data.get('effective_date'):
                item['effective_date'] = data['effective_date']
            if tmap and tmap[law].get('category'):
                item['category'] = tmap[law]['category']
            result[law] = item
            report.append((law, len(arts), len(db)))
            time.sleep(a.slow)

        if a.keep_open:
            input('按回车结束...')
        browser.close()

    os.makedirs(os.path.dirname(a.out) or '.', exist_ok=True)
    with open(a.out, 'w', encoding='utf-8') as f:
        json.dump(result, f, ensure_ascii=False, indent=1)
    print('\n提取结果已保存: %s' % a.out)


def cn_num(text):
    s = text.replace('第', '').replace('条', '')
    digits = {'零': 0, '〇': 0, '一': 1, '二': 2, '两': 2, '三': 3, '四': 4,
              '五': 5, '六': 6, '七': 7, '八': 8, '九': 9}
    units = {'十': 10, '百': 100, '千': 1000}
    total = num = 0
    for ch in s:
        if ch in digits:
            num = digits[ch]
        elif ch in units:
            u = units[ch]
            if num == 0:
                num = 1
            total += num * u
            num = 0
    return total + num


if __name__ == '__main__':
    main()
