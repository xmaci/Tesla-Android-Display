"""N10 — the whole trip on MCU1 with no page kept by the browser (worst case):
phone there → person leaves (phone gone) → car sleeps; on waking the browser restores its tab while the phone's
address answers nothing (car still on its mobile network) → car joins the hotspot (phone answers) → TeslaDroid opens."""
import os, socket, subprocess, sys, threading, time, json, urllib.request
os.environ['TD_NO_APPCACHE'] = '1'
from drive import Emu
HERE = os.path.dirname(os.path.abspath(__file__)); B = 'http://127.0.0.1:7777'
res = []
def check(n, ok, info=''): res.append(ok); print(('PASS ' if ok else 'FAIL ') + n + ('  — ' + str(info)[:160] if info else ''), flush=True)
def mock_up():
    subprocess.Popen('cd ' + HERE + '/.. && exec python3 mock.py >/tmp/mock4.out 2>&1', shell=True)
    for _ in range(50):
        try: urllib.request.urlopen(B + '/_stats', timeout=1); return
        except Exception: time.sleep(0.1)
def mock_down(): subprocess.run("pkill -9 -f '^python3 mock.py'", shell=True); time.sleep(0.5)
def log(): return json.loads(urllib.request.urlopen(B + '/_log').read())
def black_hole(stop):
    s = socket.socket(); s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1); s.bind(('127.0.0.1', 7777)); s.listen(100); s.settimeout(0.2); held = []
    while not stop.is_set():
        try: c, _ = s.accept(); held.append(c)
        except socket.timeout: pass
    for c in held: c.close()
    s.close()

mock_down(); mock_up()
e = Emu(); e.open(B + '/'); time.sleep(4)
check('trip: page connected', any(m.startswith('hello') for m in log()))
mock_down(); t0 = time.time(); url = ''
while time.time() - t0 < 60:
    time.sleep(1)
    try: url = e.js('location.href')
    except Exception: pass
    if url.startswith('data:'): break
check('person left: tab moved to the waiting page ≤ 40 s', url.startswith('data:') and time.time() - t0 <= 40, '%.0f s, %s' % (time.time() - t0, url[:40]))
txt = e.js('document.body ? document.body.innerText : ""')
check('waiting page shows text, not white', 'TeslaDroid' in txt, txt[:60])
e.cmd('shot /tmp/waiting.png'); e.close()

# car wakes: the browser restores the same tab while the phone's address answers nothing
stop = threading.Event(); th = threading.Thread(target=black_hole, args=(stop,)); th.start()
e = Emu(); e.p.stdin.write('open ' + url + '\n'); e.p.stdin.flush(); time.sleep(3)
txt = e.js('document.body ? document.body.innerText : ""')
check('car woke on its mobile network: waiting page shown at once', 'TeslaDroid' in txt, txt[:60])
time.sleep(8)
check('still waiting, no white page', 'TeslaDroid' in e.js('document.body ? document.body.innerText : ""'))
stop.set(); th.join(); mock_up(); t1 = time.time(); ok = False
while time.time() - t1 < 20:
    time.sleep(0.5)
    if any(m.startswith('hello') for m in log()): ok = True; break
check('car joined the hotspot: TeslaDroid opened by itself', ok, '%.1f s after the phone answered' % (time.time() - t1))
check('no JS errors', not e.console(), e.console()[:3])
e.close(); mock_down()
print('SUMMARY %d/%d' % (sum(res), len(res))); sys.exit(0 if all(res) else 1)
