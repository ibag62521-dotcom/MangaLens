# 만화 사이트를 휴대폰 화면 크기로 열어 페이지별 스크린샷을 찍습니다. (번역 점검용)
# usage: python capture.py OUTDIR PAGES URL [URL...]
import sys, time, hashlib, os
from playwright.sync_api import sync_playwright

out, pages, urls = sys.argv[1], int(sys.argv[2]), sys.argv[3:]
os.makedirs(out, exist_ok=True)
UA = "Mozilla/5.0 (Linux; Android 14; SM-S921N) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

def digest(b): return hashlib.md5(b).hexdigest()

with sync_playwright() as p:
    browser = p.chromium.launch()
    for n, url in enumerate(urls, 1):
        ctx = browser.new_context(viewport={"width": 412, "height": 915}, device_scale_factor=2.625,
                                  is_mobile=True, has_touch=True, user_agent=UA, locale="ja-JP")
        page = ctx.new_page()
        try:
            page.goto(url, wait_until="domcontentloaded", timeout=45000)
        except Exception as e:
            print(f"site{n} load failed {e}", flush=True)
        time.sleep(9)
        # 쿠키·연령 확인·앱 안내 같은 창을 닫아 봅니다.
        for label in ["すべてのCookieを受け入れる", "同意する", "同意", "OK", "閉じる", "はい", "18歳以上", "続ける", "読む", "タテ読み"]:
            try:
                el = page.get_by_text(label, exact=True).first
                if el.is_visible(timeout=500): el.click(timeout=1500); time.sleep(1.5)
            except Exception: pass
        last = None
        shot_no = 0
        tries = 0
        while shot_no < pages and tries < pages * 3:
            tries += 1
            img = page.screenshot()
            d = digest(img)
            if d != last:
                shot_no += 1
                open(f"{out}/site{n}-p{shot_no}.png", "wb").write(img)
                print(f"site{n} p{shot_no} {url}", flush=True)
                last = d
            # 다음 페이지: 오른쪽→왼쪽 뷰어는 ←키(또는 왼쪽 누르기), 세로 스크롤 뷰어는 아래로 내립니다.
            moved = False
            for act in ("key", "tap", "wheel"):
                try:
                    if act == "key": page.keyboard.press("ArrowLeft")
                    elif act == "tap": page.touchscreen.tap(30, 400)
                    else: page.mouse.wheel(0, 700)
                except Exception: pass
                time.sleep(3)
                if digest(page.screenshot()) != d: moved = True; break
            if not moved: break
        ctx.close()
    browser.close()
