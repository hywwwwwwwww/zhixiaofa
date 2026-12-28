# -*- coding: utf-8 -*-
"""把 Markdown 转成符合课程排版规范的 .docx（三线表 / 三级标题 / 首行缩进 2 字符）。

用法：
    python tools/build-docx.py <源md> <输出docx>
默认值对应《API 接口文档》。
"""
import os
import re
import sys
import docx
from docx import Document
from docx.enum.section import WD_SECTION
from docx.enum.table import WD_TABLE_ALIGNMENT
from docx.enum.text import WD_ALIGN_PARAGRAPH, WD_LINE_SPACING
from docx.oxml import OxmlElement
from docx.oxml.ns import qn
from docx.shared import Cm, Pt

_DEFAULT_SRC = r'D:/aiwork/workbuddy/zhixiaofa/docs/API接口文档.md'
_DEFAULT_OUT = r'D:/aiwork/workbuddy/zhixiaofa/职小法-API接口文档.docx'
SRC = sys.argv[1] if len(sys.argv) > 1 else _DEFAULT_SRC
OUT = sys.argv[2] if len(sys.argv) > 2 else _DEFAULT_OUT

CN_TITLE1 = '黑体'
CN_TITLE2 = '楷体'
CN_TITLE3 = '宋体'
CN_BODY = '宋体'
EN_FONT = 'Times New Roman'
MONO = 'Consolas'

SZ_H1 = Pt(16)      # 三号
SZ_H2 = Pt(16)      # 三号
SZ_H3 = Pt(14)      # 四号
SZ_BODY = Pt(12)    # 小四
SZ_CAP = Pt(10.5)   # 五号


def set_run_font(run, cn, en, size, bold=False):
    run.font.size = size
    run.font.bold = bold
    run.font.color.rgb = docx.shared.RGBColor(0, 0, 0)
    run.font.name = en
    rpr = run._element.get_or_add_rPr()
    rfonts = rpr.find(qn('w:rFonts'))
    if rfonts is None:
        rfonts = OxmlElement('w:rFonts')
        rpr.append(rfonts)
    rfonts.set(qn('w:ascii'), en)
    rfonts.set(qn('w:hAnsi'), en)
    rfonts.set(qn('w:cs'), en)
    rfonts.set(qn('w:eastAsia'), cn)


def first_line_2chars(p, chars=200):
    """真正的「首行缩进 2 字符」：写 firstLineChars，同时给 firstLine 兜底值。"""
    pPr = p._p.get_or_add_pPr()
    ind = pPr.find(qn('w:ind'))
    if ind is None:
        ind = OxmlElement('w:ind')
        pPr.append(ind)
    ind.set(qn('w:firstLineChars'), str(chars))
    ind.set(qn('w:firstLine'), str(int(chars / 100 * 240)))  # 12pt*2 = 480 twips


def clear_indent(p):
    pPr = p._p.get_or_add_pPr()
    ind = pPr.find(qn('w:ind'))
    if ind is None:
        ind = OxmlElement('w:ind')
        pPr.append(ind)
    for attr in ('w:firstLine', 'w:firstLineChars', 'w:left', 'w:leftChars',
                 'w:right', 'w:hanging', 'w:hangingChars'):
        ind.set(qn(attr), '0')


def unescape(s):
    return (s.replace('\\{', '{').replace('\\}', '}').replace('\\|', '|')
             .replace('\\*', '*').replace('\\_', '_').replace('\\$', '$')
             .replace('\\`', '`').replace('\\[', '[').replace('\\]', ']'))


# 圆点符号在打印时最清楚（原 md 用彩色 emoji，灰阶打印会糊成一团）
MARKS = {'🟢': '○', '🔵': '●', '🔴': '◆', '🟡': '◇',
         '✅': '√', '✔': '√', '❌': '×', '✗': '×',
         '⚠️': '', '⚠': '', '📌': '', '💡': '', '🚀': ''}


def demark(s):
    for k, v in MARKS.items():
        s = s.replace(k, v)
    return s


TOKEN = re.compile(r'(\*\*.+?\*\*|`[^`]+`)')


def add_runs(p, text, cn, en, size, bold=False):
    text = demark(unescape(text))
    for tok in TOKEN.split(text):
        if not tok:
            continue
        if tok.startswith('**') and tok.endswith('**') and len(tok) > 4:
            r = p.add_run(tok[2:-2])
            set_run_font(r, cn, en, size, True)
        elif tok.startswith('`') and tok.endswith('`') and len(tok) > 2:
            r = p.add_run(tok[1:-1])
            set_run_font(r, cn, en, size, bold)
        else:
            r = p.add_run(tok)
            set_run_font(r, cn, en, size, bold)


def body_para(doc, text, center=False, keep_next=False):
    p = doc.add_paragraph()
    pf = p.paragraph_format
    # 列表项左对齐：两端对齐会把「·」与正文之间的空格拉得很夸张（长条目尤其明显）
    is_item = text.lstrip().startswith('· ')
    pf.alignment = (WD_ALIGN_PARAGRAPH.CENTER if center
                    else (WD_ALIGN_PARAGRAPH.LEFT if is_item else WD_ALIGN_PARAGRAPH.JUSTIFY))
    pf.space_before = Pt(0)
    pf.space_after = Pt(0)
    pf.line_spacing = 1.5
    pf.keep_with_next = keep_next
    if is_item:
        # 悬挂缩进：项目符号在 1 字符处，正文与续行在 2 字符处对齐
        clear_indent(p)
        pf.left_indent = Pt(24)
        pf.first_line_indent = Pt(-12)
    else:
        first_line_2chars(p)
    add_runs(p, text, CN_BODY, EN_FONT, SZ_BODY)
    return p


def strip_marks(text):
    t = demark(unescape(text))
    t = re.sub(r'\s*[（(]\s*[○●◆◇]\s*[）)]\s*$', '', t)
    return t


def heading(doc, text, level):
    text = strip_marks(text)
    p = doc.add_paragraph()
    pf = p.paragraph_format
    pf.alignment = WD_ALIGN_PARAGRAPH.LEFT
    pf.line_spacing = 1.5
    pf.keep_with_next = True
    if level == 1:
        pf.space_before, pf.space_after = Pt(12), Pt(6)
        cn, size, bold = CN_TITLE1, SZ_H1, False
    elif level == 2:
        pf.space_before, pf.space_after = Pt(12), Pt(6)
        cn, size, bold = CN_TITLE2, SZ_H2, True
    else:
        pf.space_before, pf.space_after = Pt(6), Pt(3)
        cn, size, bold = CN_TITLE3, SZ_H3, True
    clear_indent(p)
    add_runs(p, text, cn, EN_FONT, size, bold)
    # 大纲级别，便于生成目录/导航
    pPr = p._p.get_or_add_pPr()
    outline = OxmlElement('w:outlineLvl')
    outline.set(qn('w:val'), str(level - 1))
    pPr.append(outline)
    return p


def code_block(doc, lines):
    for i, line in enumerate(lines):
        p = doc.add_paragraph()
        pf = p.paragraph_format
        pf.alignment = WD_ALIGN_PARAGRAPH.LEFT
        pf.space_before = Pt(3) if i == 0 else Pt(0)
        pf.space_after = Pt(3) if i == len(lines) - 1 else Pt(0)
        pf.line_spacing = 1.0
        pf.keep_together = True
        pf.keep_with_next = i < len(lines) - 1
        clear_indent(p)
        r = p.add_run(line if line else ' ')
        set_run_font(r, CN_BODY, MONO, Pt(9))


# ---------------------------------------------------------------- 三线表

def _borders_xml(top_sz, bottom_sz):
    return (
        '<w:tblBorders %s>'
        '<w:top w:val="single" w:sz="%d" w:space="0" w:color="000000"/>'
        '<w:left w:val="none" w:sz="0" w:space="0" w:color="auto"/>'
        '<w:bottom w:val="single" w:sz="%d" w:space="0" w:color="000000"/>'
        '<w:right w:val="none" w:sz="0" w:space="0" w:color="auto"/>'
        '<w:insideH w:val="none" w:sz="0" w:space="0" w:color="auto"/>'
        '<w:insideV w:val="none" w:sz="0" w:space="0" w:color="auto"/>'
        '</w:tblBorders>'
    ) % ('xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"', top_sz, bottom_sz)


def _text_weight(s):
    """按「中文算 2、西文算 1」估算显示宽度，用于分配列宽。"""
    s = demark(unescape(s or ''))
    w = 0.0
    for ch in s:
        w += 2.0 if ord(ch) > 0x2E80 else 1.0
    return w


def _col_widths(rows, total_twips):
    """列宽：常见表头组合直接给定版式；其余按内容宽度估算。单位 twips（1cm≈567）。"""
    ncol = max(len(r) for r in rows)
    header = tuple(demark(unescape(c)).strip() for c in rows[0])
    profiles = {
        ('方法', '路径', '权限', '说明'): (1.8, 5.2, 1.6, 6.0),
        ('方法', '路径', '说明'): (1.8, 6.3, 6.5),
        ('码', '含义', '码', '含义'): (2.6, 4.7, 2.6, 4.7),
        ('标记', '含义'): (3.2, 11.4),
        ('业务域', 'Servlet', '方法级接口数'): (8.2, 3.0, 3.4),
        ('风险', '措施'): (3.2, 11.4),
    }
    if len(header) == 3 and '完成情况' in header[1]:
        cm = (3.6, 6.8, 4.2)
        widths = [int(c / sum(cm) * total_twips) for c in cm]
        widths[-1] += total_twips - sum(widths)
        return widths

    if header == ('页面', '图表', '数据来源', '交互'):
        cm = (2.4, 3.6, 4.6, 4.0)
        widths = [int(c / sum(cm) * total_twips) for c in cm]
        widths[-1] += total_twips - sum(widths)
        return widths

    if len(header) == 2 and header[0] in ('断点', '场景', '风险', '依赖', '标记'):
        cm = (3.4, 11.2)
        widths = [int(c / sum(cm) * total_twips) for c in cm]
        widths[-1] += total_twips - sum(widths)
        return widths

    if header == ('检查项', '操作', '期望'):
        cm = (3.2, 6.0, 5.4)
        widths = [int(c / sum(cm) * total_twips) for c in cm]
        widths[-1] += total_twips - sum(widths)
        return widths

    if header[:2] == ('问题', '影响'):
        cm = (4.0, 5.0, 5.6)
        widths = [int(c / sum(cm) * total_twips) for c in cm]
        widths[-1] += total_twips - sum(widths)
        return widths

    if header[:2] == ('检查项', '方法'):
        cm = (3.4, 6.6, 4.6)
        widths = [int(c / sum(cm) * total_twips) for c in cm]
        widths[-1] += total_twips - sum(widths)
        return widths

    _profiles2 = {
        ('断点', '目标宽度', '主要变化'): (3.2, 2.6, 8.8),
        ('口径', '总数', '有 JSDoc', '覆盖率'): (5.4, 2.2, 2.9, 4.1),
        ('标签', '何时必填', '写法'): (2.8, 3.2, 8.6),
        ('项目', '数量', '现状与原因', '处理'): (3.8, 1.5, 5.9, 3.4),
        ('指标', '数值'): (7.2, 7.4),
        ('段', '写法', '含义', '例'): (2.2, 3.2, 4.4, 4.8),
        ('界面', '块', '元素示例', '修饰符示例'): (2.4, 2.8, 5.0, 4.4),
        ('前缀', '用途', '数量', '说明'): (2.2, 3.8, 1.6, 7.0),
        ('顺序', '段落', '说明'): (1.6, 4.4, 8.6),
        ('课程要求（阶段五）', '本文档对应章节', '现状'): (5.4, 3.4, 5.8),
        ('测试类型', '工具', '用例 / 样本', '通过', '失败', '说明'): (3.1, 2.5, 1.7, 1.2, 1.1, 4.6),
        ('统计口径', '行覆盖率', '指令覆盖率', '分支覆盖率', '方法覆盖率'): (3.2, 3.0, 2.9, 2.6, 2.6),
        ('测试类', '用例数', '覆盖的业务规则'): (5.0, 1.3, 8.1),
        ('测试类', '用例数', '覆盖点'): (5.0, 1.3, 8.1),
        ('编号', '失败用例', '失败现象与根因', '修复方式', '结果'): (0.9, 4.4, 4.2, 3.6, 1.2),
        ('检查项', '请求', '实测结果'): (3.0, 5.6, 5.8),
        ('指标', '优化前（基线）', '优化后', '变化'): (3.4, 3.8, 3.4, 3.4),
        ('编号', '性能瓶颈', '优化措施', '实测收益'): (1.1, 3.4, 4.8, 5.1),
        ('项目', '配置'): (3.0, 11.4),
        ('配置项', '取值'): (4.2, 10.2),
        ('查询', '优化前平均', '优化后平均', '变化', 'EXPLAIN 关键字段'): (3.2, 1.7, 1.7, 1.4, 6.4),
        ('资源', '原始体积（字节）', 'gzip 后（字节）', '减少', '说明'): (4.2, 2.5, 2.5, 1.6, 3.6),
        ('接口', '样本数', '优化前平均', '优化后平均', '变化', 'P95 前→后'): (3.8, 1.2, 2.0, 2.0, 1.3, 2.4),
        ('编号', '瓶颈', '优化措施', '现状'): (1.1, 3.6, 5.0, 4.6),
        ('组件', '版本', '说明'): (2.6, 2.2, 9.6),
        ('编号', '优化项', '优化前', '优化后', '变化'): (1.0, 3.5, 3.4, 3.4, 3.1),
        ('项目', '值'): (3.0, 11.4),
    }
    if header in _profiles2:
        cm2 = _profiles2[header]
        widths = [int(c / sum(cm2) * total_twips) for c in cm2]
        widths[-1] += total_twips - sum(widths)
        return widths

    if header == ('列', '能力'):
        cm = (3.4, 11.2)
        widths = [int(c / sum(cm) * total_twips) for c in cm]
        widths[-1] += total_twips - sum(widths)
        return widths

    if header == ('分组', '页面', '文件', '主要能力'):
        cm = (2.4, 2.2, 4.6, 5.4)
        widths = [int(c / sum(cm) * total_twips) for c in cm]
        widths[-1] += total_twips - sum(widths)
        return widths

    if header[:2] == ('依赖', '版本/来源'):
        cm = (3.0, 5.0, 6.6)
        widths = [int(c / sum(cm) * total_twips) for c in cm]
        widths[-1] += total_twips - sum(widths)
        return widths

    if header[:2] == ('时间', '页面'):
        cm = (2.2, 2.4, 5.2, 4.8)
        widths = [int(c / sum(cm) * total_twips) for c in cm]
        widths[-1] += total_twips - sum(widths)
        return widths

    if len(header) == 5 and '观察点' in header[1]:
        cm = (2.9, 5.2, 1.3, 2.3, 2.9)
        widths = [int(c / sum(cm) * total_twips) for c in cm]
        widths[-1] += total_twips - sum(widths)
        return widths

    if header == ('方法', '路径', '说明'):
        longest = max((_text_weight(r[1]) for r in rows[1:] if len(r) > 1), default=0)
        cm = (1.8, 4.8, 8.0) if longest <= 26 else (1.8, 6.3, 6.5)
        widths = [int(c / sum(cm) * total_twips) for c in cm]
        widths[-1] += total_twips - sum(widths)
        return widths

    cm = profiles.get(header)
    if cm and len(cm) == ncol:
        widths = [int(c / sum(cm) * total_twips) for c in cm]
        widths[-1] += total_twips - sum(widths)
        return widths

    weights = []
    for ci in range(ncol):
        vals = [_text_weight(r[ci]) for r in rows if ci < len(r)]
        head = _text_weight(rows[0][ci]) if ci < len(rows[0]) else 0
        body = vals[1:] or [0]
        weights.append(max(head, min(max(body), 50)) + 2)
    s = sum(weights)
    min_tw = 1300
    widths = [max(min_tw, int(total_twips * w / s)) for w in weights]
    over = sum(widths) - total_twips
    if over > 0:
        big = [i for i, w in enumerate(widths) if w > min_tw]
        if big:
            base = sum(widths[j] for j in big)
            for i in big:
                widths[i] -= int(over * widths[i] / base)
    return widths


def three_line_table(doc, rows):
    ncol = max(len(r) for r in rows)
    table = doc.add_table(rows=len(rows), cols=ncol)
    table.alignment = WD_TABLE_ALIGNMENT.CENTER
    table.autofit = False

    total_twips = int((21 - 3.18 * 2) / 2.54 * 1440)     # 版心宽度，单位 twips
    widths = _col_widths(rows, total_twips)

    tblPr = table._tbl.tblPr
    for old in tblPr.findall(qn('w:tblBorders')):
        tblPr.remove(old)
    tblPr.append(docx.oxml.parse_xml(_borders_xml(12, 12)))  # 上下 1.5 磅 = 12 个 1/8 磅
    for old in tblPr.findall(qn('w:tblW')):
        tblPr.remove(old)
    tw = OxmlElement('w:tblW')
    tw.set(qn('w:type'), 'dxa')
    tw.set(qn('w:w'), str(total_twips))
    tblPr.append(tw)
    for old in tblPr.findall(qn('w:tblLayout')):
        tblPr.remove(old)
    lay = OxmlElement('w:tblLayout')
    lay.set(qn('w:type'), 'fixed')
    tblPr.append(lay)
    # 单元格左右边距收窄到 0.1cm，给文字腾出可排空间
    for old in tblPr.findall(qn('w:tblCellMar')):
        tblPr.remove(old)
    mar = OxmlElement('w:tblCellMar')
    for side, w in (('top', 0), ('left', 57), ('bottom', 0), ('right', 57)):
        e = OxmlElement('w:%s' % side)
        e.set(qn('w:w'), str(w))
        e.set(qn('w:type'), 'dxa')
        mar.append(e)
    tblPr.append(mar)

    for ci in range(ncol):
        table.columns[ci].width = docx.shared.Twips(widths[ci])

    for ri, rowdata in enumerate(rows):
        row = table.rows[ri]
        trPr = row._tr.get_or_add_trPr()
        if ri == 0:                       # 表头跨页重复
            th = OxmlElement('w:tblHeader')
            trPr.append(th)
        else:                             # 正文行禁止跨页断开
            cs = OxmlElement('w:cantSplit')
            trPr.append(cs)
        for ci in range(ncol):
            cell = row.cells[ci]
            cell.width = docx.shared.Twips(widths[ci])
            text = rowdata[ci] if ci < len(rowdata) else ''
            cell.vertical_alignment = (docx.enum.table.WD_ALIGN_VERTICAL.CENTER if ri == 0
                                       else docx.enum.table.WD_ALIGN_VERTICAL.TOP)
            p = cell.paragraphs[0]
            pf = p.paragraph_format
            is_mark = demark(unescape(text.strip())) in ('○', '●', '◆', '◇', '√', '×')
            pf.alignment = (WD_ALIGN_PARAGRAPH.CENTER if (ri == 0 or is_mark)
                            else WD_ALIGN_PARAGRAPH.LEFT)
            pf.space_before = Pt(1)
            pf.space_after = Pt(1)
            pf.line_spacing = 1.0
            pf.keep_with_next = (ri < len(rows) - 1)
            clear_indent(p)
            add_runs(p, text.strip() if text else '', CN_BODY, EN_FONT, SZ_CAP)
            if ri == 0:
                # 表头下线 0.75 磅 = 6 个 1/8 磅
                tcPr = cell._tc.get_or_add_tcPr()
                tcb = OxmlElement('w:tcBorders')
                bottom = OxmlElement('w:bottom')
                bottom.set(qn('w:val'), 'single')
                bottom.set(qn('w:sz'), '6')
                bottom.set(qn('w:space'), '0')
                bottom.set(qn('w:color'), '000000')
                tcb.append(bottom)
                tcPr.append(tcb)
    return table


FIG_SEQ = [0]
IMG_DIR = ['']


def add_figure(doc, title, rel_path):
    """插入居中图片 + 图下方的图标题（五号、居中、与图片同页）。"""
    path = rel_path if os.path.isabs(rel_path) else os.path.join(IMG_DIR[0], rel_path)
    FIG_SEQ[0] += 1
    p = doc.add_paragraph()
    pf = p.paragraph_format
    pf.alignment = WD_ALIGN_PARAGRAPH.CENTER
    pf.space_before = Pt(6)
    pf.space_after = Pt(3)
    pf.line_spacing = 1.0
    pf.keep_with_next = True          # 图与图标题不分页
    clear_indent(p)
    from docx.shared import Cm as _Cm
    p.add_run().add_picture(path, width=_Cm(13.2))

    cap = doc.add_paragraph()
    cpf = cap.paragraph_format
    cpf.alignment = WD_ALIGN_PARAGRAPH.CENTER
    cpf.space_before = Pt(0)
    cpf.space_after = Pt(12)
    cpf.line_spacing = 1.0
    cpf.keep_together = True
    clear_indent(cap)
    r = cap.add_run('图 %d  %s' % (FIG_SEQ[0], title))
    set_run_font(r, CN_BODY, EN_FONT, SZ_CAP)


TABLE_SEQ = [0]


def clean_heading(text):
    t = strip_marks(text)
    t = re.sub(r'^[0-9.]+ *', '', t)
    t = re.sub(r'^[一二三四五六七八九十]+、', '', t)
    t = t.replace('`', '').strip()
    return t


def caption(doc, rows, heading_text):
    TABLE_SEQ[0] += 1
    header = ' '.join(rows[0])
    name = clean_heading(heading_text)
    if '方法' in header and '路径' in header:
        sep = ' ' if name and name[-1].isascii() and name[-1].isalnum() else ''
        text = '%s%s接口一览' % (name, sep)
    elif '码' in header and '含义' in header:
        text = '错误码定义'
    elif '标记' in header:
        text = '权限标记说明'
    elif '业务域' in header:
        text = '接口按业务域分布'
    elif '措施' in header and '优化' not in header and '瓶颈' not in header:
        text = '安全措施汇总'
    else:
        text = name
    p = doc.add_paragraph()
    pf = p.paragraph_format
    pf.alignment = WD_ALIGN_PARAGRAPH.CENTER
    pf.space_before = Pt(6)
    pf.space_after = Pt(3)
    pf.line_spacing = 1.0
    pf.keep_with_next = True          # 表标题不与表格分离
    clear_indent(p)
    r = p.add_run('表 %d  %s' % (TABLE_SEQ[0], text))
    set_run_font(r, CN_BODY, EN_FONT, SZ_CAP)


# ---------------------------------------------------------------- 解析 Markdown

def _is_list_item(text):
    return (text.startswith('· ') or re.match(r'^[0-9]+[.、]\s', text) is not None
            or re.match(r'^（[0-9]+）', text) is not None)


def _join(prev, nxt):
    """段落续行拼接：西文之间补空格，中英文交界处也补一个空格，纯中文直接相连。"""
    if not prev:
        return nxt
    a_s, b_s = prev.rstrip('`*'), nxt.lstrip('`*')
    if not a_s or not b_s:
        return prev + nxt
    a, b = a_s[-1], b_s[0]
    if a.isascii() and a.isalnum() and b.isascii() and b.isalnum():
        return prev + ' ' + nxt
    latin = lambda c: c.isascii() and c.isalnum()
    cjk = lambda c: ord(c) > 0x2E80
    if (latin(a) and cjk(b)) or (cjk(a) and latin(b)):
        return prev + ' ' + nxt
    return prev + nxt


def parse(md_text):
    lines = md_text.split('\n')
    blocks, i = [], 0
    prev_p = None          # 上一个可续行段落在 blocks 里的下标
    while i < len(lines):
        line = lines[i].rstrip()
        if line.startswith('```'):
            prev_p = None
            i += 1
            buf = []
            while i < len(lines) and not lines[i].startswith('```'):
                buf.append(lines[i].rstrip())
                i += 1
            i += 1
            blocks.append(('code', buf))
            continue
        if line.startswith('|') and i + 1 < len(lines) and re.match(r'^\|[\s:|-]+\|$', lines[i + 1].strip()):
            prev_p = None
            rows = []
            while i < len(lines) and lines[i].strip().startswith('|'):
                raw = lines[i].strip()
                if not re.match(r'^\|[\s:|-]+\|$', raw):
                    inner = raw[1:-1] if raw.startswith('|') and raw.endswith('|') else raw
                    cells = [c.strip() for c in re.split(r'(?<!\\)\|', inner)]
                    rows.append(cells)
                i += 1
            blocks.append(('table', rows))
            continue
        m_img = re.match(r'^!\[(.+?)\]\((.+?)\)$', line.strip())
        if m_img:
            prev_p = None
            blocks.append(('img', (m_img.group(1).strip(), m_img.group(2).strip())))
            i += 1
            continue
        if line.startswith('# '):
            prev_p = None
            blocks.append(('h0', line[2:].strip()))
        elif line.startswith('## '):
            prev_p = None
            blocks.append(('h1', line[3:].strip()))
        elif line.startswith('### '):
            prev_p = None
            blocks.append(('h2', line[4:].strip()))
        elif line.strip() == '---' or line.strip() == '':
            prev_p = None
        elif re.match(r'^\*\*[^*].*\*\*$', line.strip()):
            prev_p = None
            blocks.append(('h3', line.strip().strip('*').strip().rstrip('：:').strip()))
        else:
            text = line.strip()
            if text.startswith('&gt;'):
                text = text[4:].strip()
            if text.startswith('>'):
                text = text.lstrip('>').strip()
            if re.match(r'^[-*] +', text):
                text = '· ' + re.sub(r'^[-*] +', '', text)
            indented = bool(re.match(r'^\s{2,}', line))      # 列表项的续行
            if prev_p is not None and (
                    (not _is_list_item(text) and not _is_list_item(blocks[prev_p][1]))
                    or (indented and _is_list_item(blocks[prev_p][1]) and not _is_list_item(text))):
                blocks[prev_p] = ('p', _join(blocks[prev_p][1], text))
            else:
                blocks.append(('p', text))
                prev_p = len(blocks) - 1
        i += 1
    return blocks


def build():
    IMG_DIR[0] = os.path.dirname(os.path.abspath(SRC))
    md = open(SRC, encoding='utf-8').read()
    blocks = parse(md)
    doc = Document()

    sec = doc.sections[0]
    sec.page_width, sec.page_height = Cm(21), Cm(29.7)
    sec.top_margin = sec.bottom_margin = Cm(2.54)
    sec.left_margin = sec.right_margin = Cm(3.18)

    normal = doc.styles['Normal']
    normal.font.name = EN_FONT
    normal.font.size = SZ_BODY
    normal.element.rPr.rFonts.set(qn('w:eastAsia'), CN_BODY)
    normal.paragraph_format.line_spacing = 1.5
    normal.paragraph_format.space_before = Pt(0)
    normal.paragraph_format.space_after = Pt(0)

    # 页脚页码
    footer_p = sec.footer.paragraphs[0]
    footer_p.alignment = WD_ALIGN_PARAGRAPH.CENTER
    run = footer_p.add_run()
    set_run_font(run, CN_BODY, EN_FONT, SZ_CAP)
    fld = OxmlElement('w:fldSimple')
    fld.set(qn('w:instr'), 'PAGE')
    footer_p._p.append(fld)

    last_heading = ''
    title_done = False
    for kind, content in blocks:
        if kind == 'h0' and not title_done:
            p = doc.add_paragraph()
            pf = p.paragraph_format
            pf.alignment = WD_ALIGN_PARAGRAPH.CENTER
            pf.space_before, pf.space_after = Pt(0), Pt(12)
            pf.line_spacing = 1.5
            pf.keep_with_next = True
            clear_indent(p)
            add_runs(p, content, CN_TITLE1, EN_FONT, SZ_H1)
            title_done = True
        elif kind == 'h1':
            heading(doc, content, 1)
            last_heading = content
        elif kind == 'h2':
            heading(doc, content, 2)
            last_heading = content
        elif kind == 'h3':
            heading(doc, content, 3)
        elif kind == 'p':
            body_para(doc, content)
        elif kind == 'code':
            code_block(doc, content)
        elif kind == 'img':
            add_figure(doc, content[0], content[1])
        elif kind == 'table':
            caption(doc, content, last_heading)
            three_line_table(doc, content)
            # 表格后留一点空隙，避免下一个标题贴住表格
            sp = doc.add_paragraph()
            sp.paragraph_format.space_before = Pt(0)
            sp.paragraph_format.space_after = Pt(0)
            sp.paragraph_format.line_spacing = 1.0
            sr = sp.add_run('')
            set_run_font(sr, CN_BODY, EN_FONT, Pt(6))

    doc.save(OUT)
    print('已生成:', OUT)
    print('段落数:', len(doc.paragraphs), '表格数:', len(doc.tables),
          '图片数:', FIG_SEQ[0])


if __name__ == '__main__':
    build()
