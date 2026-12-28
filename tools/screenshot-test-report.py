"""把 JaCoCo 覆盖率报告与 JMeter 压测报告截成 PNG，供测试报告插图。"""
import os
from playwright.sync_api import sync_playwright

ROOT = r'D:/aiwork/workbuddy/zhixiaofa'
OUT = os.path.join(ROOT, 'docs', 'images', 'test')
os.makedirs(OUT, exist_ok=True)

with sync_playwright() as p:
    browser = p.chromium.launch(args=['--no-proxy-server'])
    # JaCoCo：只截表格区域，放大 1.4 倍保证在 Word 中字号可读
    for url, name in [
        ('file:///' + ROOT + '/target/site/jacoco/index.html', 'jacoco-overall.png'),
        ('file:///' + ROOT + '/target/site/jacoco/com.zhixiaofa.service.impl/index.html', 'jacoco-service.png'),
    ]:
        page = browser.new_page(viewport={'width': 1700, 'height': 600}, device_scale_factor=2)
        page.goto(url)
        page.wait_for_timeout(500)
        page.evaluate("document.documentElement.style.zoom='1.4'")
        page.wait_for_timeout(200)
        info = page.evaluate("""() => {
            const ts = [...document.querySelectorAll('table')];
            const bot = Math.max(...ts.map(t => t.getBoundingClientRect().bottom));
            return {bot, w: document.documentElement.scrollWidth};
        }""")
        page.set_viewport_size({'width': int(info['w']), 'height': int(info['bot'] + 24)})
        page.wait_for_timeout(150)
        page.screenshot(path=os.path.join(OUT, name))
        print('saved', name)
        page.close()
    # JMeter Dashboard 首页
    for url, name in [
        ('file:///' + ROOT + '/docs/perf/baseline/report/index.html', 'jmeter-baseline.png'),
        ('file:///' + ROOT + '/docs/perf/after/report/index.html', 'jmeter-after.png'),
    ]:
        page = browser.new_page(viewport={'width': 1440, 'height': 1100}, device_scale_factor=2)
        page.goto(url)
        page.wait_for_timeout(1500)
        page.screenshot(path=os.path.join(OUT, name))
        print('saved', name)
        page.close()
    browser.close()
