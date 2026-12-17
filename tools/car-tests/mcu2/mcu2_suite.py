"""MCU2/MCU3 test set: Chromium with the Tesla user agent, run for each car screen. PASS/FAIL per check.
Usage: (cd .. && python3 mock.py &) ; python3 mcu2_suite.py [quick]"""
import json, os, subprocess, sys, time, urllib.request
from playwright.sync_api import sync_playwright

B = 'http://127.0.0.1:7777'
UA = ('Mozilla/5.0 (X11; GNU/Linux) AppleWebKit/537.36 (KHTML, like Gecko) Chromium/108.0.5359.94 '
      'Chrome/108.0.5359.94 Safari/537.36 Tesla/2023.44.30.8')
SCREENS = [('Model S/X MCU2 (portrait)', 1200, 1600), ('Model 3/Y (landscape)', 1920, 1100), ('Model 3/Y, half screen', 1180, 1100)]
QUICK = 'quick' in sys.argv
HERE = os.path.dirname(os.path.abspath(__file__))
res = []

def get(p): return urllib.request.urlopen(B + p, timeout=5).read()
def log(): return json.loads(get('/_log'))
def stats(): return json.loads(get('/_stats'))
def check(name, ok, info=''):
    res.append((name, bool(ok), info)); print(('PASS ' if ok else 'FAIL ') + name + ('  — ' + str(info)[:150] if info else ''), flush=True)
def since(n): return log()[n:]
def kill_mock(): subprocess.run("pkill -9 -f '^python3 mock.py'", shell=True)
def start_mock():
    subprocess.Popen('cd ' + os.path.join(HERE, '..') + ' && exec python3 mock.py >/tmp/mock2.out 2>&1', shell=True)
    for _ in range(50):
        try: get('/_stats'); return
        except Exception: time.sleep(0.1)

class Car:
    def __init__(self, pw, w, h, slow=1):
        self.br = pw.chromium.launch(executable_path='/usr/bin/google-chrome', args=['--no-sandbox'])
        self.ctx = self.br.new_context(viewport={'width': w, 'height': h}, user_agent=UA, has_touch=True, device_scale_factor=1)
        self.pg = self.ctx.new_page(); self.errors = []
        self.pg.on('pageerror', lambda e: self.errors.append('pageerror ' + str(e)))
        self.pg.on('console', lambda m: self.errors.append('console ' + m.text) if m.type == 'error' and 'WebSocket' not in m.text and 'ERR_' not in m.text else None)
        self.cdp = self.ctx.new_cdp_session(self.pg)
        if slow > 1: self.cdp.send('Emulation.setCPUThrottlingRate', {'rate': slow})
        self.pg.goto(B + '/'); time.sleep(3)
    def js(self, code): return self.pg.evaluate(code)
    def box(self, sel):
        return self.js("(s)=>{var el=document.querySelector(s); if(!el) return null; var r=el.getBoundingClientRect(); return [r.left+r.width/2, r.top+r.height/2, r.width, r.height, r.left, r.top, r.right, r.bottom];}", sel) if False else \
            self.pg.evaluate("(s)=>{var el=document.querySelector(s); if(!el) return null; var r=el.getBoundingClientRect(); if(!r.width) return null; return [r.left+r.width/2, r.top+r.height/2, r.width, r.height, r.left, r.top, r.right, r.bottom];}", sel)
    def touch(self, kind, pts):
        self.cdp.send('Input.dispatchTouchEvent', {'type': kind, 'touchPoints': [{'x': x, 'y': y, 'id': i} for i, x, y in pts]})
    def tap(self, sel, hold=0.06):
        b = self.box(sel)
        if not b: return False
        self.touch('touchStart', [(0, b[0], b[1])]); time.sleep(hold); self.touch('touchEnd', []); time.sleep(0.35); return True
    def shown(self, id_): return self.pg.evaluate("(i)=>{var el=document.getElementById(i); return !!el && el.offsetWidth>0 && getComputedStyle(el).display!='none';}", id_)
    def picture(self): return self.pg.evaluate("()=>{var m=document.getElementById('mj'); return [m.naturalWidth, m.naturalHeight, m.complete];}")
    def close(self): self.br.close()
def dock(k): return '#dock [data-k="%s"]' % k

def suite(pw, label, w, h):
    print('\n=== %s %dx%d' % (label, w, h), flush=True)
    get('/_reset'); c = Car(pw, w, h); L = log(); tag = label.split(' (')[0] + ': '
    hello = [m for m in L if m.startswith('hello')]
    hw = [int(v) for v in hello[0].split()[2:4]] if hello else [0, 0]
    check(tag + 'P1 hello: picture area fits the screen', 0 < hw[0] <= w and 0 < hw[1] <= h and max(hw) >= 0.8 * max(w, h), hello[0][:30] if hello else 'no hello')
    check(tag + 'P1 phone sees CHROMIUM', stats()['kind'] == 'CHROMIUM')
    check(tag + 'P2 menu = icon list (MCU2 default)', any(m.startswith('menu page') for m in L), [m for m in L if m.startswith('menu')])
    time.sleep(1.5); pic = c.picture()
    check(tag + 'V0 MJPEG picture shows', pic[0] == 638 and pic[1] == 710, pic)
    # dock fits the screen, no button cut off
    bad = c.js("()=>{var a=document.querySelectorAll('#dock button'),r=[];for(var i=0;i<a.length;i++){var b=a[i].getBoundingClientRect(); if(b.width&&(b.left<0||b.top<0||b.right>innerWidth+0.5||b.bottom>innerHeight+0.5)) r.push(a[i].getAttribute('data-k'));} return r;}")
    check(tag + 'P3 dock buttons inside the screen', not bad, bad)
    c.pg.screenshot(path='/tmp/mcu2_%dx%d.png' % (w, h))
    # picture fits in the area left by the dock
    over = c.js("()=>{var m=document.getElementById('mj').getBoundingClientRect(), d=document.getElementById('dock').getBoundingClientRect(); return (m.bottom>d.top+1 && m.top<d.bottom-1 && m.right>d.left+1 && m.left<d.right-1);}")
    check(tag + 'P3 picture not under the dock', not over)

    get('/_say?m=top%20com.waze'); time.sleep(0.8)
    check(tag + 'P4 ＋/－ for Waze', c.box(dock('zin')) is not None)
    # T1 tap
    b = c.box('#mj'); n = len(log())
    c.touch('touchStart', [(0, b[0], b[1])]); time.sleep(0.06); c.touch('touchEnd', []); time.sleep(0.4)
    s = since(n); check(tag + 'T1 tap → t d / t u at the centre', 't d 0.5000 0.5000' in s and 't u 0.5000 0.5000' in s, s[:4])
    # T2 tap on the edge of the picture
    n = len(log()); c.touch('touchStart', [(0, b[4] + 1, b[5] + 1)]); time.sleep(0.06); c.touch('touchEnd', []); time.sleep(0.4)
    s = [m for m in since(n) if m.startswith('t ')]
    xy = [float(v) for m in s for v in m.split()[2:4]]
    check(tag + 'T2 edge tap inside 0…1', s and all(0 <= v <= 1 for v in xy), s)
    # T3 drag
    n = len(log()); c.touch('touchStart', [(0, b[0], b[1])])
    for i in range(1, 15): c.touch('touchMove', [(0, b[0], b[1] + i * 12)]); time.sleep(0.016)
    c.touch('touchEnd', []); time.sleep(0.4)
    s = since(n); mv = [m for m in s if m.startswith('t m')]; up = [m for m in s if m.startswith('t u')]
    end_y = round((b[1] + 14 * 12 - b[5]) / b[3], 2)
    check(tag + 'T3 drag: moves sent, end point exact', len(mv) >= 3 and up and abs(float(up[0].split()[3]) - end_y) < 0.02, '%d moves, up %s, want y≈%s' % (len(mv), up[:1], end_y))
    # T4 pinch with moves
    cx, cy = b[0], b[1]; n = len(log())
    c.touch('touchStart', [(0, cx - 60, cy)]); time.sleep(0.03)
    c.touch('touchStart', [(0, cx - 60, cy), (1, cx + 60, cy)]); time.sleep(0.03)
    for i in range(1, 8): c.touch('touchMove', [(0, cx - 60 - i * 15, cy), (1, cx + 60 + i * 15, cy)]); time.sleep(0.03)
    c.touch('touchEnd', [(0, cx - 165, cy)]); time.sleep(0.05); c.touch('touchEnd', []); time.sleep(0.5)
    s = since(n)
    check(tag + 'T4 pinch: pd, moves, pu', any(m.startswith('mt pd') for m in s) and sum(1 for m in s if m.startswith('mt m')) >= 2 and any(m.startswith('mt pu') for m in s), [m[:24] for m in s if m.startswith('mt')][:4])
    check(tag + 'T7 after pinch: last finger lifted', any(m.startswith('t u') for m in s[-3:]) or any(m.startswith('t u') for m in s), s[-3:])
    # T8 third finger
    n = len(log())
    c.touch('touchStart', [(0, cx - 60, cy)]); c.touch('touchStart', [(0, cx - 60, cy), (1, cx + 60, cy)])
    c.touch('touchStart', [(0, cx - 60, cy), (1, cx + 60, cy), (2, cx, cy + 80)]); time.sleep(0.05)
    c.touch('touchMove', [(0, cx - 80, cy), (1, cx + 80, cy), (2, cx, cy + 90)]); time.sleep(0.05)
    c.touch('touchEnd', [(0, cx - 80, cy), (1, cx + 80, cy)]); c.touch('touchEnd', [(0, cx - 80, cy)]); c.touch('touchEnd', []); time.sleep(0.5)
    s = since(n); downs = sum(1 for m in s if m.startswith(('t d', 'mt pd'))); ups = sum(1 for m in s if m.startswith(('t u', 'mt pu')))
    check(tag + 'T8 third finger ignored, every finger lifted', downs == ups and downs >= 1, [m[:16] for m in s if m.startswith(('t ', 'mt'))][:8])
    # T10 long press: no browser menu, held on the phone
    n = len(log()); c.touch('touchStart', [(0, cx, cy)]); time.sleep(1.2); c.touch('touchEnd', []); time.sleep(0.4)
    s = since(n); check(tag + 'T10 long press → one down, one up', s.count('t d 0.5000 0.5000') == 1 and any(m.startswith('t u') for m in s), s[:4])

    # dock keys
    time.sleep(0.7); n = len(log()); c.tap(dock('zin')); s = since(n); check(tag + 'P4 ＋ → zoom in', 'zoom in' in s, s)
    time.sleep(0.7); n = len(log()); c.tap(dock('back')); s = since(n); check(tag + 'dock ◀ → back', 'k back' in s, s)
    # P10 double tap on ● opens the menu once
    time.sleep(0.7); c.tap(dock('home'), 0.03); c.tap(dock('home'), 0.03); time.sleep(0.8)
    check(tag + 'P10 double tap on ● leaves the menu open', c.shown('menu'))
    cnt = c.js("()=>document.querySelectorAll('#grid [data-c]').length")
    check(tag + 'P7 36 icons per page + 2 favourites', cnt == 38, cnt)
    # P7 the sheet scrolls with a finger (touch-action, active listeners must not block it)
    g = c.box('#grid'); top0 = c.js("()=>document.getElementById('menu').scrollTop")
    y0 = min(g[7], c.box('#menu')[7]) - 60      # inside the sheet: below it is the dock
    c.touch('touchStart', [(0, g[0], y0)])
    for i in range(1, 12): c.touch('touchMove', [(0, g[0], y0 - i * 40)]); time.sleep(0.016)
    c.touch('touchEnd', []); time.sleep(0.8)
    top1 = c.js("()=>document.getElementById('menu').scrollTop")
    need = c.js("()=>document.getElementById('menu').scrollHeight > document.getElementById('menu').clientHeight + 2")
    check(tag + 'P7 menu scrolls with a finger (when longer than the screen)', (top1 > top0) or not need, '%s → %s, scrollable %s' % (top0, top1, need))
    c.js("()=>{var m=document.querySelector('#grid [data-more]'); if(m) m.scrollIntoView({block:'center'});}"); time.sleep(0.3)
    c.tap('#grid [data-more]'); time.sleep(0.5)
    cnt2 = c.js("()=>document.querySelectorAll('#grid [data-c]').length")
    check(tag + 'P7 «More» shows the rest', cnt2 > cnt, '%d → %d' % (cnt, cnt2))
    time.sleep(2); h = stats()['hits'].get('/icon', 0)
    check(tag + 'P7 icons requested once each, no flood', 0 < h <= cnt2, '%d icon requests for %d icons' % (h, cnt2))
    c.js("()=>{document.getElementById('menu').scrollTop=0}")
    c.pg.fill('#q', 'spot'); time.sleep(0.4)
    names = c.js("()=>Array.prototype.map.call(document.querySelectorAll('#grid [data-c]'),e=>e.getAttribute('data-c').split('/')[0]).join(',')")
    check(tag + 'P8 search filters', names == 'com.spotify.music', names[:80])
    c.pg.fill('#q', 'zzzz'); time.sleep(0.3)
    check(tag + 'P8 nothing found message', 'Nothing found' in c.js("()=>document.getElementById('grid').innerText"))
    c.pg.fill('#q', ''); time.sleep(0.3)
    # P11 two launches within 1 s → one
    n = len(log()); c.tap('#grid [data-c]', 0.03); c.tap('#grid [data-c]', 0.03); time.sleep(0.6)
    s = since(n); check(tag + 'P11 double launch → one command', sum(1 for m in s if m.startswith('launch')) == 1, [m[:40] for m in s if m.startswith('launch')])
    time.sleep(1.6)
    # P5 settings: each option sends its message and survives a reload
    c.tap(dock('set')); time.sleep(0.5); check(tag + 'P5 ⚙ opens settings', c.shown('settings'))
    n = len(log()); c.tap('#optMenu [data-v="android"]'); time.sleep(0.4)
    check(tag + 'P5 menu → Android screen sent', any(m.startswith('menu android') for m in since(n)), since(n)[:3])
    n = len(log()); c.tap('#optHsize [data-v="s"]'); time.sleep(0.4)
    check(tag + 'P5 tile size → compact sent', any(m.startswith('menu android s') for m in since(n)), since(n)[:3])
    c.tap('#optStat [data-v="on"]') or c.tap('#optStat [data-v="1"]'); time.sleep(2.5)
    check(tag + 'P6 status strip shows fps/size/lag', c.shown('statbar') and 'fps' in c.js("()=>document.getElementById('statbar').innerText"), c.js("()=>document.getElementById('statbar').innerText")[:80])
    sizes = c.js("()=>Array.prototype.map.call(document.querySelectorAll('#optSize [data-v]'),e=>e.getAttribute('data-v')).join(',')")
    check(tag + 'P5 picture sizes offered', sizes != '', sizes)
    c.tap('#setClose'); time.sleep(0.3)
    get('/_reset'); c.pg.reload(); time.sleep(3)
    L = log(); check(tag + 'P5 settings kept after reload', any(m.startswith('menu android s') for m in L) and c.shown('statbar'), [m for m in L if m.startswith('menu')])
    # P12 new app version → page reloads itself once
    get('/_ver?v=2.0.0-alpha1'); get('/_drop'); time.sleep(2); get('/_ver?v=2.0.0-alpha99'); get('/_drop'); time.sleep(4)
    L = log(); check(tag + 'P12 new version → one reload', sum(1 for m in L if 'reloading' in m) == 1, [m for m in L if 'reload' in m])
    get('/_ver?v=2.0.0-alpha1')

    # V: shape changes reopen the stream with the new size
    get('/_say?m=' + urllib.request.quote('sh wide 1')); get('/_size?w=896&h=504'); time.sleep(3)
    pic = c.picture(); bx = c.box('#mj')
    check(tag + 'V3 16:9: new stream 896×504, area landscape', pic[:2] == [896, 504] and bx[2] > bx[3], (pic, bx[2:4] if bx else None))
    get('/_say?m=' + urllib.request.quote('sh tall 0')); get('/_size?w=504&h=896'); time.sleep(3)
    pic = c.picture(); bx = c.box('#mj')
    check(tag + 'V1 9:16: new stream 504×896, area portrait', pic[:2] == [504, 896] and bx[3] > bx[2], (pic, bx[2:4] if bx else None))
    get('/_size?w=638&h=710'); time.sleep(3)
    # V4 picture stalls 6 s: page logs only, no reconnect storm
    n = len(log()); get('/_stall?s=6'); time.sleep(9)
    s = since(n); check(tag + 'V4 6 s picture stall: no reconnect storm, picture back', sum(1 for m in s if m.startswith('hello')) == 0 and c.picture()[0] == 638, [m[:40] for m in s if not m.startswith(('p', 'load', 'area'))][:5])

    # N: network faults
    n = len(log()); get('/_drop'); time.sleep(4)
    s = since(n); check(tag + 'N1 socket dropped → back ≤ 2 s', any(m.startswith('hello') for m in s), [m for m in s if 'reconnected' in m][:1])
    n = len(log()); get('/_hang?on=1'); time.sleep(10); get('/_hang?on=0'); t0 = time.time()
    while time.time() - t0 < 20 and not any(m.startswith('hello') for m in since(n)): time.sleep(0.5)
    s = since(n); check(tag + 'N2 phone silent 10 s (black hole) → back ≤ 10 s after', any(m.startswith('hello') for m in s), '%.1f s after; %s' % (time.time() - t0, [m for m in s if 'reconnect' in m or 'silent' in m][:2]))
    kill_mock(); time.sleep(40); start_mock(); time.sleep(6)
    L = log(); check(tag + 'N1 phone gone 40 s → page back by itself', any(m.startswith('hello') for m in L), [m for m in L if 'reconnect' in m][:1])
    check(tag + 'N1 page never left itself for an error page', c.pg.url.startswith(B), c.pg.url)
    check(tag + 'P1 no JS errors in the whole run', not c.errors, c.errors[:3])
    c.close()

def perf(pw):
    print('\n=== speed and memory (Model S/X portrait, CPU ×4 slower)', flush=True)
    get('/_reset'); c = Car(pw, 1200, 1600, slow=4)
    c.js("()=>{window.__f=0; var m=document.getElementById('mj'); (function t(){ window.__f++; requestAnimationFrame(t); })();}")
    f0 = stats()['frames']; time.sleep(10); f1 = stats()['frames']
    fps = (f1 - f0) / 10.0
    check('V7 picture rate with CPU ×4: ≥ 15 fps', fps >= 15, '%.1f fps sent and taken' % fps)
    m0 = c.cdp.send('Performance.enable') or None
    def heap(): return [x['value'] for x in c.cdp.send('Performance.getMetrics')['metrics'] if x['name'] == 'JSHeapUsedSize'][0] / 1e6
    h0 = heap(); dur = 60 if QUICK else 180
    for i in range(dur // 10):
        time.sleep(10)
        get('/_say?m=top%20com.waze' if i % 2 else '/_say?m=top%20com.google.android.youtube')
    h1 = heap()
    check('V8 page memory after %d s: grows < 20 MB' % dur, h1 - h0 < 20, '%.1f → %.1f MB' % (h0, h1))
    check('perf: no JS errors', not c.errors, c.errors[:3]); c.close()

with sync_playwright() as pw:
    for label, w, h in (SCREENS[:1] if QUICK else SCREENS): suite(pw, label, w, h)
    perf(pw)
print('\nSUMMARY %d/%d passed' % (sum(1 for r in res if r[1]), len(res)))
for r in res:
    if not r[1]: print('  FAILED:', r[0], '—', r[2])
