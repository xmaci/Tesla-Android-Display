"""N13 — the page's picture and connection under faults, on both car browsers. python3 t_soak.py <mcu1|mcu2> [minutes]
Picture stream breaks several times in a row, the phone has no stream any more, then random faults (connection dropped,
phone silent, phone gone, picture broken) for minutes: after each one the page must be connected with a picture asked for."""
import json, os, random, subprocess, sys, time, urllib.request
HERE = os.path.dirname(os.path.abspath(__file__)); sys.path.insert(0, os.path.join(HERE, 'mcu1'))
KIND = sys.argv[1]; MIN = float(sys.argv[2]) if len(sys.argv) > 2 else 3; B = 'http://127.0.0.1:7777'; res = []
def check(n, ok, info=''): res.append(bool(ok)); print(('PASS ' if ok else 'FAIL ') + n + ('  — ' + str(info)[:200] if info != '' else ''), flush=True)
def get(p): return urllib.request.urlopen(B + p, timeout=5).read()
def up():
    subprocess.Popen('cd ' + HERE + ' && exec python3 mock.py >/tmp/mock9.out 2>&1', shell=True)
    for _ in range(50):
        try: get('/_stats'); return
        except Exception: time.sleep(0.1)
def down(): subprocess.run("pkill -9 -f '^python3 mock.py'", shell=True); time.sleep(0.3)
def st(): return json.loads(get('/_stats'))
def mj(): return st()['hits'].get('/mjpeg', 0)
down(); up()
if KIND == 'mcu1':
    from drive import Emu
    os.environ.pop('TD_NO_APPCACHE', None); os.environ.pop('TD_KEEP_CACHE', None)
    e = Emu(); e.open(B + '/'); js = e.js; console = e.console; mem = lambda: int(open('/proc/%d/statm' % e.p.pid).read().split()[1]) * 4 // 1024
else:
    from playwright.sync_api import sync_playwright
    pw = sync_playwright().start(); br = pw.chromium.launch(channel='chrome', args=['--no-sandbox'])
    pg = br.new_page(viewport={'width': 1180, 'height': 919}, user_agent='Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/136.0.0.0 Safari/537.36 Tesla/2026.8')
    errs = []; pg.on('pageerror', lambda x: errs.append(str(x))); pg.goto(B + '/'); js = lambda c: str(pg.evaluate(c)); console = lambda: errs; mem = lambda: int(js('Math.round(performance.memory.usedJSHeapSize/1048576)'))
def state(): 
    try: return js('window.tdState ? window.tdState() : location.href')
    except Exception as x: return repr(x)
def pic():
    if KIND == 'mcu1': return True                      # QtWebKit 5.212 shows no multipart MJPEG: requests are counted instead
    return int(js("document.getElementById('mj').naturalWidth")) > 1
time.sleep(4)
get('/_mj?bad=4'); get('/_drop'); time.sleep(16); n = mj(); time.sleep(3)
check('picture broken 4 times in a row: asked for until it comes', st()['frames'] > 0 and n >= 5 and pic(), '%d requests' % n)
n = mj(); get('/_mj?dead=1'); time.sleep(11)
check('phone has no picture stream: the page opens it again', mj() > n and pic(), '%d → %d requests' % (n, mj()))
n = mj(); time.sleep(12); check('a healthy stream is left alone', mj() == n, '%d → %d' % (n, mj()))
n = mj(); get('/_mj?end=1'); get('/_drop'); time.sleep(20); k = mj() - n; get('/_mj'); time.sleep(8)
check('a stream that keeps ending: retried, but not a storm', 2 <= k <= 14 and pic(), '%d requests in 20 s' % k)
random.seed(13); m0 = mem(); end = time.time() + MIN * 60; rounds = 0; bad = []
while time.time() < end:
    how = random.choice(['drop', 'drops', 'silent', 'gone', 'gone long', 'mj', 'size']); rounds += 1
    if how == 'drop': get('/_drop')
    elif how == 'drops':
        for _ in range(5): get('/_drop'); time.sleep(random.random())
    elif how == 'silent': get('/_hang?on=1'); time.sleep(9); get('/_hang?on=0')
    elif how.startswith('gone'): down(); time.sleep(3 if how == 'gone' else 27); up()
    elif how == 'mj': get('/_mj?bad=3'); get('/_drop')
    elif how == 'size': get('/_size?w=%d&h=%d' % random.choice([(638, 358), (400, 710), (638, 710)]))
    t0 = time.time(); ok = False; f0 = -1
    while time.time() - t0 < 14:
        time.sleep(0.5)
        try:
            s = state(); f = st()['frames']
            if ' ws 1 ' in ' ' + s and f0 >= 0 and f > f0 and pic(): ok = True; break
            f0 = f
        except Exception: pass
    if not ok: bad.append((how, state()[:120]))
    time.sleep(1.5)
check('random faults, %d rounds: connected with a picture within 14 s every time' % rounds, rounds > 3 and not bad, bad or '%s min' % MIN)
time.sleep(3); check('memory does not grow', mem() < m0 + 60, '%d → %d MB' % (m0, mem())); check('no JS errors', not console(), console()[:3])
e.close() if KIND == 'mcu1' else br.close(); down()
print('SUMMARY %d/%d passed' % (sum(res), len(res))); os._exit(0 if all(res) else 1)
