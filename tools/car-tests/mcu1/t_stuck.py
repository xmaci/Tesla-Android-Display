"""N11 — sockets stuck on the car's mobile network (report 19.12 16:34–16:39: the car woke, joined the hotspot and its
browser sent nothing for 4 min). Before the hotspot, the browser's requests to the phone's address leave over LTE and
are never answered; after the car changes network those connections stay stuck (their address is the LTE one) and the
browser's few connections per host stay used up. Here: while «on LTE» every new connection to :7777 is redirected to a
holder that never answers; when the car «joins the hotspot» the redirect is removed but the held connections stay
held. TeslaDroid must open within seconds anyway."""
import os, socket, subprocess, sys, threading, time, json, urllib.request
from drive import Emu
HERE = os.path.dirname(os.path.abspath(__file__)); B = 'http://127.0.0.1:7777'
RULE = '-t nat %s OUTPUT -p tcp -d 127.0.0.1 --dport 7777 -j REDIRECT --to-ports 7799'
res = []
def check(n, ok, info=''): res.append(ok); print(('PASS ' if ok else 'FAIL ') + n + ('  — ' + str(info)[:160] if info else ''), flush=True)
def mock_up():
    subprocess.Popen('cd ' + HERE + '/.. && exec python3 mock.py >/tmp/mock5.out 2>&1', shell=True)
    for _ in range(50):
        try: urllib.request.urlopen(B + '/_stats', timeout=1); return
        except Exception: time.sleep(0.1)
def mock_down(): subprocess.run("pkill -9 -f '^python3 mock.py'", shell=True); time.sleep(0.5)
def log(): return json.loads(urllib.request.urlopen(B + '/_log').read())
held = []
def holder(stop):
    s = socket.socket(); s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1); s.bind(('127.0.0.1', 7799)); s.listen(500); s.settimeout(0.2)
    while not stop.is_set():
        try: c, _ = s.accept(); held.append(c)
        except socket.timeout: pass
    s.close()
def lte(on): subprocess.run('iptables ' + (RULE % ('-A' if on else '-D')), shell=True, check=False, stderr=subprocess.DEVNULL)
lte(False); lte(False)
stop = threading.Event(); th = threading.Thread(target=holder, args=(stop,), daemon=True); th.start()

def case(name, wait_waiting):
    global held
    mock_down(); mock_up(); urllib.request.urlopen(B + '/_reset').read()
    e = Emu(); e.open(B + '/'); time.sleep(4)
    check(name + ': page connected', any(m.startswith('hello') for m in log()))
    mock_down(); lte(True); n0 = len(held)
    time.sleep(wait_waiting)
    url = ''
    try: url = e.js('location.href')
    except Exception: pass
    lte(False); mock_up(); t1 = time.time(); ok = False
    while time.time() - t1 < 25:
        time.sleep(0.5)
        try:
            if any(m.startswith('hello') for m in log()): ok = True; break
        except Exception: pass
    check(name + ': opened ≤ 15 s after joining the hotspot', ok and time.time() - t1 <= 15,
          '%.1f s · %d connections stuck on LTE · was on %s' % (time.time() - t1, len(held) - n0, url[:30]))
    e.close()

case('A main page, 15 s on LTE', 15)
case('B waiting page, 60 s on LTE', 60)
case('C leaves to the waiting page while on LTE', 35)
stop.set(); mock_down()
for c in held:
    try: c.close()
    except Exception: pass
print('SUMMARY %d/%d' % (sum(res), len(res))); sys.exit(0 if all(res) else 1)
