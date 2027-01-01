"""The browser stops painting the picture while the stream goes on (30.12 15:17): the page must notice and put it right,
and must leave healthy pictures alone. In Chromium with the MCU1 user agent: QtWebKit here does not draw MJPEG.
Usage: (python3 mock.py &) ; python3 t_frozen.py"""
import json, sys, time, urllib.request
from playwright.sync_api import sync_playwright
B = 'http://127.0.0.1:7777'
UA = 'Mozilla/5.0 (X11; GNU/Linux) AppleWebKit/601.1 (KHTML, like Gecko) Tesla QtCarBrowser Safari/601.1'
get = lambda p: urllib.request.urlopen(B + p, timeout=5).read()
log = lambda: json.loads(get('/_log')); mj = lambda: json.loads(get('/_stats'))['hits'].get('/mjpeg', 0)
res = []
def check(n, ok, info=''): res.append(ok); print(('PASS ' if ok else 'FAIL ') + n + ('  — ' + str(info)[:230] if info else ''), flush=True)
def frozen(n): return [m for m in log()[n:] if 'frozen' in m]
def quiet(name, secs):
    n = len(log()); h = mj(); time.sleep(secs); check(name + ': left alone', not frozen(n) and mj() == h, frozen(n))
with sync_playwright() as pw:
    br = pw.chromium.launch(executable_path='/usr/bin/google-chrome', args=['--no-sandbox'])
    pg = br.new_context(viewport={'width': 1160, 'height': 1288}, user_agent=UA, has_touch=True).new_page(); err = []
    pg.on('pageerror', lambda e: err.append(str(e))); pg.goto(B + '/'); time.sleep(3)
    quiet('moving map', 25)
    get('/_pic?p=still'); quiet('still screen after a moving one', 25)
    get('/_pic?p=blink'); quiet('blinking cursor', 25)
    get('/_pic?p=other'); quiet('another still screen', 20)
    get('/_pic?p=move'); time.sleep(5)
    def recover(name):
        n = len(log()); h = mj(); get('/_pic?freeze=1' if 'home' not in name else '/_pic?freeze=1'); t = time.time()
        if 'home' in name: time.sleep(1); get('/_pic?p=other')
        while time.time() - t < 60 and mj() == h: time.sleep(0.5)
        took = time.time() - t; time.sleep(3)
        check(name, mj() > h and took < 45, '%.0f s · %s' % (took, frozen(n)))
        return took
    recover('map frozen: noticed, picture opened again')
    a = pg.screenshot(); time.sleep(1); check('the picture moves again', pg.screenshot() != a)
    check('one picture element, wired', pg.evaluate("document.querySelectorAll('#mj').length === 1 && !!document.getElementById('mj').onerror"))
    time.sleep(125); recover('frozen when home was pressed (still screen under it)')
    get('/_pic?p=move'); time.sleep(45); n = len(log()); get('/_pic?freeze=1'); time.sleep(60)
    s = log()[n:]; check('frozen again soon after: the page opens itself anew', any('opening the page anew' in m for m in s) and any(m.startswith('hello') for m in s), frozen(n))
    # speed test (⚙): without and with the picture, the picture is back after it
    get('/_pic?p=move'); time.sleep(3); n = len(log())
    pg.evaluate("document.querySelector('#dock [data-a=set]') ? 0 : 0"); pg.evaluate("document.getElementById('settings').style.display='block'"); time.sleep(0.5)
    pg.tap('#bSpeed'); h = mj(); time.sleep(14); f0 = json.loads(get('/_stats'))['frames']; time.sleep(40); s = [m for m in log()[n:] if 'speed test' in m]
    check('speed test: both measured', len(s) == 1 and 'no picture' in s[0] and '(max' in s[0], s); a = pg.screenshot(); time.sleep(1)
    check('speed test: picture back after it', pg.screenshot() != a and mj() >= h + 2, '%d → %d' % (h, mj()))
    check('no JS errors', not err, err[:2]); br.close()
print('\nSUMMARY %d/%d passed' % (sum(res), len(res))); sys.exit(0 if all(res) else 1)
