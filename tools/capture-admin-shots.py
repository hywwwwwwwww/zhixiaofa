# -*- coding: utf-8 -*-
"""补充抓取后台其余模块的界面截图（供阶段四交付说明使用）。

前置：项目已在 http://127.0.0.1:8080/zhixiaofa 运行，管理员账号可用。
用法：python tools/capture-admin-shots.py
"""
import os
import time

from playwright.sync_api import sync_playwright

BASE = 'http://127.0.0.1:8080/zhixiaofa'
OUT = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), 'docs', 'images', 'demo')

PAGES = [
    ('11-laws.png', 'admin/laws.html', 1.4),
    ('12-qa-admin.png', 'admin/qa.html', 1.4),
    ('13-contracts-admin.png', 'admin/contracts.html', 1.4),
    ('14-knowledge-admin.png', 'admin/knowledge.html', 1.4),
    ('15-templates-admin.png', 'admin/doc-templates.html', 1.4),
]


def main():
    os.makedirs(OUT, exist_ok=True)
    with sync_playwright() as p:
        browser = p.chromium.launch(args=['--no-proxy-server'])
        ctx = browser.new_context(viewport={'width': 1440, 'height': 900},
                                  device_scale_factor=2, locale='zh-CN')
        page = ctx.new_page()

        page.goto(BASE + '/login.html', wait_until='networkidle')
        page.fill('#login-username', 'admin')
        page.fill('#login-password', 'admin123')
        page.click('#btn-login')
        page.wait_for_load_state('networkidle')
        time.sleep(0.8)

        for name, path, wait in PAGES:
            page.goto(f'{BASE}/{path}', wait_until='networkidle')
            time.sleep(wait)
            page.screenshot(path=os.path.join(OUT, name), full_page=True)
            print('  截图:', name, '%.0f KB' % (os.path.getsize(os.path.join(OUT, name)) / 1024))

        browser.close()


if __name__ == '__main__':
    main()
