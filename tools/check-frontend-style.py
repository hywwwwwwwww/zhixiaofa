# -*- coding: utf-8 -*-
"""前端规范自检：统计 BEM 命名覆盖与 JSDoc 注释覆盖，供《前端代码规范文档》引用。"""
import os
import re

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
CSS = os.path.join(ROOT, 'src/main/webapp/css/app.css')
JS_FILES = [
    os.path.join(ROOT, 'src/main/webapp/js/common.js'),
    os.path.join(ROOT, 'src/main/webapp/admin/admin-common.js'),
]
HTML_DIRS = [os.path.join(ROOT, 'src/main/webapp/pages'),
             os.path.join(ROOT, 'src/main/webapp/admin'),
             os.path.join(ROOT, 'src/main/webapp')]

BEM = re.compile(r'^zf-[a-z0-9]+(-[a-z0-9]+)*(__[a-z0-9]+(-[a-z0-9]+)*)?(--[a-z0-9]+(-[a-z0-9]+)*)?$')


def css_audit():
    src = open(CSS, encoding='utf-8').read()
    # 去掉注释与 @media 包裹，只留选择器
    src = re.sub(r'/\*.*?\*/', '', src, flags=re.S)
    classes = set(re.findall(r'\.([A-Za-z][\w-]*)', src))
    zf = [c for c in classes if c.startswith('zf-')]
    ok, bad = [], []
    for c in zf:
        (ok if BEM.match(c) else bad).append(c)
    blocks = {c.split('__')[0].split('--')[0] for c in ok}
    elems = [c for c in ok if '__' in c]
    mods = [c for c in ok if '--' in c]
    return sorted(zf), ok, bad, blocks, elems, mods


def html_classes():
    used = set()
    for d in HTML_DIRS:
        for name in os.listdir(d):
            if not name.endswith('.html'):
                continue
            src = open(os.path.join(d, name), encoding='utf-8').read()
            for attr in re.findall(r'class="([^"]+)"', src):
                for c in attr.split():
                    if c.startswith('zf-'):
                        used.add(c)
    return used


def js_audit():
    total, documented, samples = 0, 0, []
    for f in JS_FILES:
        lines = open(f, encoding='utf-8').read().split('\n')
        for i, line in enumerate(lines):
            m = re.match(r'\s*(?:function\s+(\w+)|(?:var\s+)?(ZF\.\w+)\s*=\s*function)', line)
            if not m:
                continue
            total += 1
            name = m.group(1) or m.group(2)
            # 向上找最近的注释块
            j = i - 1
            while j >= 0 and lines[j].strip() == '':
                j -= 1
            if j >= 0 and lines[j].strip().endswith('*/'):
                # 回溯到 /** 开头
                k = j
                while k >= 0 and '/**' not in lines[k] and '*/' not in lines[k][:-2]:
                    k -= 1
                block = '\n'.join(lines[max(0, k):j + 1])
                if '@param' in block or '@returns' in block or '*/' in block:
                    documented += 1
                    if len(samples) < 3 and '@param' in block:
                        samples.append((name, block))
    return total, documented, samples


if __name__ == '__main__':
    zf, ok, bad, blocks, elems, mods = css_audit()
    used = html_classes()
    undocumented_used = sorted(c for c in used if c not in zf)
    print('=== CSS ===')
    print('zf- 前缀类总数:', len(zf))
    print('BEM 合规:', len(ok), '| 不合规:', len(bad), bad[:10])
    print('块:', len(blocks), '元素:', len(elems), '修饰符:', len(mods))
    print('HTML 中使用但 CSS 未定义（可能是 JS 钩子/动态类）:', len(undocumented_used), undocumented_used[:12])

    total, documented, samples = js_audit()
    print('\n=== JS ===')
    print('函数/方法总数:', total, '| 有 JSDoc:', documented,
          '| 覆盖率: %.1f%%' % (documented * 100.0 / total))
    for name, block in samples:
        print('---', name, '---')
        print(block[:300])
