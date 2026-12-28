#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
把官网全文提取结果（tools/fetch-law-full.py 的 --targets 产出）写回 law_article。

处理规则：
  1) 库里已有的法规（如《职业病防治法》88 条骨架）：只补「正文为空」的条（content），
     已有正文、标题、分类、序号都不动；官网有但库里缺的条号会补插（按条号排序后的名次给 seq）。
  2) 库里没有的法规（官网无目录树、此前未入库的劳动相关法规）：按条入库——
     law_name、article_no、seq（1..N）、category（按章节/法规名推断）、title（章节）、
     content（按官方版式排版）、effective_date、source=flk_npc、source_id=bbbs。
  3) 写库前整表备份到 law_article_bak_fulltext；只动 law_article；默认预演，--apply 才写。

用法：
  python tools/apply-law-full.py --result backup/law_fetch_all.json            # 预演（只统计，不写库）
  python tools/apply-law-full.py --result backup/law_fetch_all.json --apply    # 真正写入
"""
import argparse
import importlib.util
import json
import os
import re
import subprocess
import sys

try:
    sys.stdout.reconfigure(encoding='utf-8', errors='replace')
except Exception:
    pass

_HERE = os.path.dirname(os.path.abspath(__file__))
_spec = importlib.util.spec_from_file_location('zxf_fetch_law', os.path.join(_HERE, 'fetch-law-full.py'))
fl = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(fl)

BACKUP_TABLE = 'law_article_bak_fulltext'


def sqlstr(s):
    """字符串 → UTF-8 十六进制字面量（避免引号/转义/编码问题）"""
    if s is None:
        return 'NULL'
    return "CONVERT(UNHEX('%s') USING utf8mb4)" % str(s).encode('utf-8').hex()


def infer_category(text):
    """与 LawSyncService.inferCategory 同一套分类规则"""
    t = text or ''
    if any(k in t for k in ('劳动合同', '订立', '集体合同', '劳务派遣', '非全日制', '竞业限制')):
        return '劳动合同'
    if any(k in t for k in ('工资', '报酬', '最低工资', '支付')):
        return '劳动报酬'
    if any(k in t for k in ('工时', '休息', '休假', '年假', '加班', '工作时间')):
        return '工作时间与休息休假'
    if any(k in t for k in ('社会保险', '社保', '工伤', '失业', '生育', '养老', '医疗')):
        return '社会保险'
    if any(k in t for k in ('解除', '终止', '经济补偿', '赔偿')):
        return '解除与终止'
    if any(k in t for k in ('竞业', '保密')):
        return '保密与竞业限制'
    return '其他'


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--result', default='backup/law_fetch_all.json')
    ap.add_argument('--noart', default=None, help='无条文法规（批复/决议等）的全文 JSON（title -> {bbbs, full_text, effective_date}）；按 article_no=全文 单条入库')
    ap.add_argument('--apply', action='store_true')
    ap.add_argument('--mysql', default=None)
    ap.add_argument('--db-config', default='src/main/resources/db.properties')
    a = ap.parse_args()

    conf = fl.load_db_conf(a.db_config)
    conf['mysql'] = a.mysql or fl.find_mysql()

    result = json.load(open(a.result, encoding='utf-8'))
    db_laws = [x.strip() for x in fl.mysql_query(conf, 'SELECT DISTINCT law_name FROM law_article;').splitlines() if x.strip()]
    db_laws = set(db_laws)

    stmts = []
    new_laws = []            # (law, n)
    filled_laws = []         # (law, filled_n, missing_n)
    skipped_empty = []       # 提取到 0 条（无法按条切分）
    errors = []              # 提取失败
    for law, item in result.items():
        if not item or item.get('error'):
            errors.append((law, (item or {}).get('error', 'error')))
            continue
        arts = item.get('articles') or {}
        # 剔除误切：正文以标点开头的（如跨行引用「第十一条、第十二条…」被当成条首）
        bad = [no for no, t in arts.items()
               if not (t or '').strip() or (t or '').strip()[0] in '、，。；：）,.;:']
        if bad:
            print('  · %s 剔除疑似误切条目: %s' % (law, '、'.join(bad)))
            arts = {k: v for k, v in arts.items() if k not in bad}
        if not arts:
            skipped_empty.append(law)
            continue
        chapters = item.get('chapters') or {}
        eff = item.get('effective_date')
        eff_sql = ("DATE '%s'" % eff) if eff and re.fullmatch(r'\d{4}-\d{2}-\d{2}', str(eff)) else 'NULL'
        bbbs = item.get('bbbs')

        if law in db_laws:
            # 已有法规：只补空正文（+ 官网有而库里缺的条号）
            existing = set(x.strip() for x in fl.mysql_query(
                conf, "SELECT article_no FROM law_article WHERE law_name=%s;" % sqlstr(law)).splitlines() if x.strip())
            blanks = set(x.strip() for x in fl.mysql_query(
                conf,
                "SELECT article_no FROM law_article WHERE law_name=%s AND (content IS NULL OR TRIM(content)='');"
                % sqlstr(law)).splitlines() if x.strip())
            filled = 0
            missing = 0
            for no, text in arts.items():
                if no in blanks:
                    content = fl.format_official(law, no, text)
                    stmts.append(
                        "UPDATE law_article SET content=%s, updated_at=NOW() WHERE law_name=%s AND article_no=%s LIMIT 1;"
                        % (sqlstr(content), sqlstr(law), sqlstr(no)))
                    filled += 1
            # 官网有该条而库里缺（例如骨架漏了）：按该法规全部条号排序后的名次补插
            missing_nos = [no for no in arts if no not in existing]
            if missing_nos:
                all_nos = sorted(existing | set(missing_nos), key=fl.cn_num)
                rank = {no: i + 1 for i, no in enumerate(all_nos)}
                for no in missing_nos:
                    title = chapters.get(no)
                    cat = infer_category(((title or '') + ' ' + law).strip())
                    stmts.append(
                        "INSERT INTO law_article (law_name, article_no, seq, category, title, content, keywords, "
                        "effective_date, source, source_id, created_at, updated_at) VALUES "
                        "(%s, %s, %d, %s, %s, %s, NULL, %s, 'flk_npc', %s, NOW(), NOW());"
                        % (sqlstr(law), sqlstr(no), rank[no], sqlstr(cat), sqlstr(title),
                           sqlstr(fl.format_official(law, no, arts[no])), eff_sql, sqlstr(bbbs)))
                    missing += 1
            filled_laws.append((law, filled, missing))
        else:
            # 新法规：按条入库
            nos = sorted(arts, key=fl.cn_num)
            for i, no in enumerate(nos, 1):
                title = chapters.get(no)
                cat = infer_category(((title or '') + ' ' + law).strip())
                stmts.append(
                    "INSERT INTO law_article (law_name, article_no, seq, category, title, content, keywords, "
                    "effective_date, source, source_id, created_at, updated_at) VALUES "
                    "(%s, %s, %d, %s, %s, %s, NULL, %s, 'flk_npc', %s, NOW(), NOW());"
                    % (sqlstr(law), sqlstr(no), i, sqlstr(cat), sqlstr(title),
                       sqlstr(fl.format_official(law, no, arts[no])), eff_sql, sqlstr(bbbs)))
            new_laws.append((law, len(nos)))

    print('提取结果: %s（%d 部）' % (a.result, len(result)))
    print('  已有法规补空正文: %d 部，共补 %d 条；补插缺失条 %d 条' % (
        len(filled_laws), sum(x[1] for x in filled_laws), sum(x[2] for x in filled_laws)))
    for law, f, m in filled_laws:
        if f or m:
            print('    - %s：补正文 %d 条%s' % (law, f, ('，补插条 %d 条' % m) if m else ''))
    print('  新入库法规: %d 部，共 %d 条' % (len(new_laws), sum(x[1] for x in new_laws)))
    for law, n in new_laws:
        print('    + %s（%d 条）' % (law, n))
    if skipped_empty:
        print('  无法按「第X条」切分（未入库）: %d 部' % len(skipped_empty))
        for law in skipped_empty:
            print('    x %s' % law)
    if errors:
        print('  提取失败: %d 部' % len(errors))
        for law, e in errors:
            print('    ! %s: %s' % (law, e))

    # 无条文法规（批复/决议/复函等）：按 article_no=「全文」单条入库
    noart_rows = []
    if a.noart and os.path.exists(a.noart):
        na = json.load(open(a.noart, encoding='utf-8'))
        for law, it in na.items():
            text = (it.get('full_text') or '').strip()
            if not text or law in db_laws:
                continue
            eff = it.get('effective_date')
            eff_sql = ("DATE '%s'" % eff) if eff and re.fullmatch(r'\d{4}-\d{2}-\d{2}', str(eff)) else 'NULL'
            cat = infer_category(law)
            stmts.append(
                "INSERT INTO law_article (law_name, article_no, seq, category, title, content, keywords, "
                "effective_date, source, source_id, created_at, updated_at) VALUES "
                "(%s, %s, 1, %s, %s, %s, NULL, %s, 'flk_npc', %s, NOW(), NOW());"
                % (sqlstr(law), sqlstr('全文'), sqlstr(cat), sqlstr(law),
                   sqlstr(text), eff_sql, sqlstr(it.get('bbbs'))))
            noart_rows.append((law, len(text)))
        if noart_rows:
            print('  无条文法规按「全文」单条入库: %d 部' % len(noart_rows))
            for law, n in noart_rows:
                print('    + %s（全文 %d 字）' % (law, n))

    print('  待执行 SQL: %d 条（UPDATE %d / INSERT %d）' % (
        len(stmts), sum(1 for s in stmts if s.startswith('UPDATE')),
        sum(1 for s in stmts if s.startswith('INSERT'))))

    if not stmts:
        print('没有需要写入的数据。')
        return
    if not a.apply:
        print('\n（预演模式，未写库；确认无误后加 --apply）')
        return

    # 备份 + 执行
    fl.mysql_query(conf, 'DROP TABLE IF EXISTS %s;' % BACKUP_TABLE)
    fl.mysql_query(conf, 'CREATE TABLE %s AS SELECT * FROM law_article;' % BACKUP_TABLE)
    print('\n已备份原表到 %s（%d 行）' % (
        BACKUP_TABLE, int(fl.mysql_query(conf, 'SELECT COUNT(*) FROM %s;' % BACKUP_TABLE).strip() or 0)))
    sql_text = '\n'.join(stmts) + '\n'
    tmp = os.path.join(_HERE, '..', 'backup', '_apply_law_full.sql')
    with open(tmp, 'w', encoding='utf-8') as f:
        f.write(sql_text)
    args = [conf['mysql'], '-h', conf['host'], '-P', conf['port'], '-u', conf['user'], '-p' + conf['pwd'],
            '--default-character-set=utf8mb4', conf['db']]
    p = subprocess.run(args, input=sql_text.encode('utf-8'), capture_output=True, timeout=300)
    err = '\n'.join(l for l in p.stderr.decode('utf-8', 'replace').split('\n') if 'Using a password' not in l).strip()
    try:
        os.remove(tmp)
    except Exception:
        pass
    if err and 'ERROR' in err:
        raise SystemExit('写库失败：' + err[:500])
    print('写入完成：%d 条 SQL 已执行。' % len(stmts))


if __name__ == '__main__':
    main()
