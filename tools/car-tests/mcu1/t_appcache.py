"""Car woke before it joined the hotspot: the phone's address answers nothing (a socket that never replies).
With the kept page (Application Cache) the page must show at once and connect when the phone comes."""
import os, socket, subprocess, sys, threading, time, json, urllib.request, shutil
from drive import Emu
HERE = os.path.dirname(os.path.abspath(__file__)); B = 'http://127.0.0.1:7777'
def mock_up():
    subprocess.Popen('cd ' + HERE + '/.. && exec python3 mock.py >/tmp/mock3.out 2>&1', shell=True)
    for _ in range(50):
        try: urllib.request.urlopen(B + '/_stats', timeout=1); return
        except Exception: time.sleep(0.1)
def mock_down(): subprocess.run("pkill -9 -f '^python3 mock.py'", shell=True); time.sleep(0.5)
def black_hole(stop):
    s = socket.socket(); s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1); s.bind(('127.0.0.1', 7777)); s.listen(50); s.settimeout(0.2); held = []
    while not stop.is_set():
        try: c, _ = s.accept(); held.append(c)          # take it, never answer
        except socket.timeout: pass
    for c in held: c.close()
    s.close()
def run(cache):
    shutil.rmtree('/tmp/emu1-appcache', ignore_errors=True)
    if not cache: os.environ['TD_NO_APPCACHE'] = '1'
    else: os.environ.pop('TD_NO_APPCACHE', None)
    mock_down(); mock_up()
    os.environ.pop('TD_KEEP_CACHE', None); e = Emu(); e.open(B + '/'); time.sleep(5); os.environ['TD_KEEP_CACHE'] = '1'          # yesterday's trip: the page was opened once with the phone
    cached = e.js('window.applicationCache ? window.applicationCache.status : -1')
    e.close(); mock_down()
    stop = threading.Event(); t = threading.Thread(target=black_hole, args=(stop,)); t.start()
    e = Emu(); t0 = time.time()
    e.p.stdin.write('open ' + B + '/\n'); e.p.stdin.flush()   # the car restores its tab: no phone yet
    shown = None
    for _ in range(40):
        time.sleep(0.25)
        try:
            if e.js('typeof window.tdState') == 'function': shown = time.time() - t0; break
        except Exception: pass
    stop.set(); t.join(); time.sleep(0.5); mock_up(); t1 = time.time(); back = None
    for _ in range(60):
        time.sleep(0.5)
        L = json.loads(urllib.request.urlopen(B + '/_log').read())
        if any(m.startswith('hello') for m in L): back = time.time() - t1; break
    e.close(); mock_down()
    return cached, shown, back
ok = True
for cache in (False, True):
    c, s, b = run(cache)
    if cache and (s is None or s > 3 or b is None or b > 5): ok = False
    print('%-22s cache status %s · page shown %s · connected after phone came %s' % ('with kept page:' if cache else 'without (today):', c,
          ('%.1f s' % s) if s is not None else 'NEVER (white)', ('%.1f s' % b) if b is not None else 'NEVER'))
print('FAIL' if not ok else 'PASS', 'N9 car woke before the hotspot: kept page shows at once and connects')
sys.exit(0 if ok else 1)
