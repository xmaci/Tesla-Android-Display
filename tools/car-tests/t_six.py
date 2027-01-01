"""MCU1's browser never gives back the connection of a replaced picture stream; it has six per address and port (reports
13.12 18:11, 30.12 15:17, 01.01 19:59: black picture, no request at all). Chromium has the same six: every stream's
connection is kept busy here by a request that never ends, on the port that stream used. Needs mock.py."""
import json, sys, time, urllib.request
from playwright.sync_api import sync_playwright
B = 'http://127.0.0.1:7777'
UA = 'Mozilla/5.0 (X11; GNU/Linux) AppleWebKit/601.1 (KHTML, like Gecko) Tesla QtCarBrowser Safari/601.1'
get = lambda p: urllib.request.urlopen(B + p, timeout=5).read()
hits = lambda k: json.loads(get('/_stats'))['hits'].get(k, 0)
log = lambda: json.loads(get('/_log'))
res = []
def check(n, ok, info=''): res.append(bool(ok)); print(('PASS ' if ok else 'FAIL ') + n + ('  — ' + str(info)[:230] if info else ''), flush=True)
LEAK = "(function(){var u=document.getElementById('mj').src; var i=new Image(); (window.__held=window.__held||[]).push(i); i.src=u.split('/mjpeg')[0]+'/_hold?'+Math.random(); return u.split('/mjpeg')[0];})()"
with sync_playwright() as pw:
    br = pw.chromium.launch(executable_path='/usr/bin/google-chrome', args=['--no-sandbox'])
    pg = br.new_context(viewport={'width': 1160, 'height': 1288}, user_agent=UA, has_touch=True).new_page(); err = []
    pg.on('pageerror', lambda e: err.append(str(e))); pg.goto(B + '/'); time.sleep(3)
    used = []; bad = []
    for i in range(14):
        used.append(pg.evaluate(LEAK)[-5:]); h = hits('/mjpeg'); w, hh = ((896, 504), (504, 896))[i % 2]
        get('/_size?w=%d&h=%d' % (w, hh)); t = time.time()
        while time.time() - t < 12 and hits('/mjpeg') == h: time.sleep(0.2)
        if hits('/mjpeg') == h: bad.append(i + 1); break
        time.sleep(0.6)
    check('14 changes of size, no connection given back: a new stream every time', not bad, 'stuck at change %s · ports %s' % (bad, used))
    a = pg.screenshot(); time.sleep(1); check('the picture moves', pg.screenshot() != a)
    h = hits('/panel'); time.sleep(33); check('the panel still loads', hits('/panel') > h, '%d → %d' % (h, hits('/panel')))
    n = len(log())
    for i in range(14):
        if any('used up' in m for m in log()[n:]): break
        get('/_size?w=%d&h=%d' % (((896, 504), (504, 896))[i % 2])); time.sleep(1.6)
    time.sleep(5); s = log()[n:]
    check('all ports used: the page opens itself anew', any('used up' in m for m in s) and any(m.startswith('hello') for m in s), [m for m in s if 'used' in m])
    check('no JS errors', not err, err[:2]); br.close()
print('\nSUMMARY %d/%d passed' % (sum(res), len(res))); sys.exit(0 if all(res) else 1)
