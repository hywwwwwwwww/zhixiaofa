# -*- coding: utf-8 -*-
"""抓取演示说明文档所需的界面截图（Playwright + Chromium）。

前置：项目已在 http://127.0.0.1:8080/zhixiaofa 运行。
用法：python tools/capture-demo-shots.py

产出：docs/images/demo/*.png
同时在 stdout 打印本次演示生成的数据 ID（问答/合同），便于事后清理。
"""
import os
import time

from playwright.sync_api import sync_playwright

BASE = 'http://127.0.0.1:8080/zhixiaofa'
OUT = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), 'docs', 'images', 'demo')
VIEWPORT = {'width': 1440, 'height': 900}


def shot(page, name, full=False):
    path = os.path.join(OUT, name)
    page.screenshot(path=path, full_page=full)
    print('  截图:', name, '%.0f KB' % (os.path.getsize(path) / 1024))


def login(page, username, password):
    page.goto(BASE + '/login.html', wait_until='networkidle')
    page.fill('#login-username', username)
    page.fill('#login-password', password)
    page.click('#btn-login')
    page.wait_for_load_state('networkidle')
    time.sleep(0.8)


def main():
    os.makedirs(OUT, exist_ok=True)
    with sync_playwright() as p:
        browser = p.chromium.launch(args=['--no-proxy-server'])
        ctx = browser.new_context(viewport=VIEWPORT, device_scale_factor=2, locale='zh-CN')
        page = ctx.new_page()

        print('[1] 登录页')
        page.goto(BASE + '/login.html', wait_until='networkidle')
        time.sleep(0.6)
        shot(page, '01-login.png')

        print('[2] 登录普通用户')
        login(page, 'zhangsan', '123456')

        print('[3] 首页')
        page.goto(BASE + '/pages/home.html', wait_until='networkidle')
        time.sleep(0.8)
        shot(page, '02-home.png')

        print('[4] 智能问答')
        page.goto(BASE + '/pages/qa.html', wait_until='networkidle')
        time.sleep(0.8)
        page.fill('#chat-input', '公司拖欠我三个月工资，还没签劳动合同，我该怎么办？')
        with page.expect_response(lambda r: '/api/qa' in r.url and r.request.method == 'POST') as resp_info:
            page.click('#chat-send')
        qa_id = None
        try:
            body = resp_info.value.json()
            qa_id = (body.get('data') or {}).get('id')
        except Exception:
            pass
        page.wait_for_load_state('networkidle')
        time.sleep(2.2)          # 等打字机/流式效果走完
        # 把最后一条问答滚到视野顶部，让「提问 + 回答开头」同时入镜
        page.evaluate("var p=document.querySelectorAll('#chat-list .zf-pair');"
                      "if(p.length){p[p.length-1].scrollIntoView({block:'start'});}")
        time.sleep(0.6)
        shot(page, '03-qa.png')
        print('  问答记录 id =', qa_id)

        print('[5] 合同审查')
        page.goto(BASE + '/pages/contract-review.html', wait_until='networkidle')
        time.sleep(0.6)
        page.click('#fill-sample')
        time.sleep(0.6)
        with page.expect_response(lambda r: '/api/contracts' in r.url and r.request.method == 'POST') as cresp:
            page.click('#cf-submit')
        cid = None
        try:
            body = cresp.value.json()
            cid = (body.get('data') or {}).get('id')
        except Exception:
            pass
        time.sleep(2.0)
        shot(page, '04-contract.png', full=True)
        print('  合同记录 id =', cid)

        print('[6] 知识广场')
        page.goto(BASE + '/pages/knowledge.html', wait_until='networkidle')
        time.sleep(1.0)
        shot(page, '05-knowledge.png')

        print('[7] 切换到管理员（换一个浏览器上下文，避免沿用普通用户会话）')
        admin_ctx = browser.new_context(viewport=VIEWPORT, device_scale_factor=2, locale='zh-CN')
        page = admin_ctx.new_page()
        login(page, 'admin', 'admin123')

        print('[8] 数据看板')
        page.goto(BASE + '/admin/index.html', wait_until='networkidle')
        time.sleep(2.4)          # 等 ECharts 动画
        shot(page, '06-dashboard.png')

        print('[9] 用户管理')
        page.goto(BASE + '/admin/users.html', wait_until='networkidle')
        time.sleep(1.2)
        shot(page, '07-users.png')

        print('[10] 编辑弹窗 + 前端校验')
        page.locator('#user-form').is_visible()
        page.locator('.js-edit').first.click()
        page.wait_for_selector('#userModal.show', timeout=5000)
        time.sleep(0.5)
        page.fill('#u-email', 'not-an-email')
        page.click('#user-save')
        time.sleep(0.8)
        shot(page, '08-user-form.png')
        page.keyboard.press('Escape')
        time.sleep(0.4)

        print('[11] 日志监控')
        page.goto(BASE + '/admin/logs.html', wait_until='networkidle')
        time.sleep(1.6)
        shot(page, '09-logs.png')

        print('[12] AI 设置')
        page.goto(BASE + '/admin/ai-settings.html', wait_until='networkidle')
        time.sleep(1.0)
        shot(page, '10-ai-settings.png')

        admin_ctx.close()
        ctx.close()
        browser.close()

        print('\n清理演示数据 ...')
        cleanup(qa_id, cid)


def cleanup(qa_id, cid):
    """登录 zhangsan 删除本次生成的问答与合同，保持演示库干净。"""
    import urllib.request
    import http.cookiejar
    import json

    cj = http.cookiejar.CookieJar()
    opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(cj))
    opener.open(urllib.request.Request(
        BASE + '/api/auth/login',
        data=json.dumps({'username': 'zhangsan', 'password': '123456'}).encode(),
        headers={'Content-Type': 'application/json'})).read()

    for url in (f'{BASE}/api/qa/{qa_id}' if qa_id else None,
                f'{BASE}/api/contracts/{cid}' if cid else None):
        if not url:
            continue
        req = urllib.request.Request(url, method='DELETE')
        try:
            print(' ', url, opener.open(req).read().decode()[:60])
        except Exception as e:
            print('  删除失败', url, e)


if __name__ == '__main__':
    main()
