"""N12 — the car wakes and restores TeslaDroid by name (photo 19.12 17:30: «7.7.7.8.sslip.io:7777» and a spinner,
nothing reached the phone). While on its mobile network the phone's address is never answered and the name may not
resolve at all; after the car joins the hotspot the name may still not resolve for a while. The kept page must show and
reach the phone (by plain address if need be) within seconds of the hotspot."""
import os, socket, subprocess, sys, threading, time, json, urllib.request, shutil
from drive import Emu
HERE = os.path.dirname(os.path.abspath(__file__)); NAME = '127.0.0.1.sslip.io'; B = 'http://127.0.0.1:7777'; U = 'http://%s:7777/' % NAME
RULE = '-t nat %s OUTPUT -p tcp -d 127.0.0.1 --dport 7777 -j REDIRECT --to-ports 7799'
res = []
def check(n, ok, info=''): res.append(ok); print(('PASS ' if ok else 'FAIL ') + n + ('  — ' + str(info)[:180] if info else ''), flush=True)
def mock_up():
    subprocess.Popen('cd ' + HERE + '/.. && exec python3 mock.py >/tmp/mock6.out 2>&1', shell=True)
    for _ in range(50):
        try: urllib.request.urlopen(B + '/_stats', timeout=1); return
        except Exception: time.sleep(0.1)
def mock_down(): subprocess.run("pkill -9 -f '^python3 mock.py'", shell=True); time.sleep(0.5)
def log(): return json.loads(urllib.request.urlopen(B + '/_log').read())
def lte(on): subprocess.run('iptables ' + (RULE % ('-A' if on else '-D')), shell=True, stderr=subprocess.DEVNULL)
# Name lookups go to tools/car-tests/fakedns.py: 'ok' answers like sslip.io, 'hang' never answers (each lookup waits ~12 s).
RESOLV = open('/etc/resolv.conf').read()
open('/etc/resolv.conf', 'w').write('nameserver 127.0.0.1\noptions timeout:2 attempts:3\n')
subprocess.run("pkill -9 -f 'fakedns.py'", shell=True); open('/tmp/fakedns.mode', 'w').write('ok')
subprocess.Popen(['python3', os.path.join(HERE, '..', 'fakedns.py')], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL); time.sleep(0.5)
def dns(on): open('/tmp/fakedns.mode', 'w').write('ok' if on else 'hang')
held = []
def holder(stop):
    s = socket.socket(); s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1); s.bind(('127.0.0.1', 7799)); s.listen(500); s.settimeout(0.2)
    while not stop.is_set():
        try: c, _ = s.accept(); held.append(c)
        except socket.timeout: pass
    s.close()
stop = threading.Event(); threading.Thread(target=holder, args=(stop,), daemon=True).start()

def case(name, sleep_on, dns_back_after):
    lte(False); lte(False); dns(True)
    shutil.rmtree('/tmp/emu1-appcache', ignore_errors=True); os.environ.pop('TD_NO_APPCACHE', None); os.environ.pop('TD_KEEP_CACHE', None)
    mock_down(); mock_up()
    e = Emu(); e.open(U); time.sleep(5); os.environ['TD_KEEP_CACHE'] = '1'
    check(name + ': trip, page connected by name', any(m.startswith('hello') for m in log()))
    if sleep_on == 'waiting':
        mock_down(); t0 = time.time(); url = ''
        while time.time() - t0 < 45:
            time.sleep(1)
            try: url = e.js('location.href')
            except Exception: pass
            if url.startswith('data:'): break
        restore = url
    else:
        restore = U
    e.close(); mock_down()
    # car wakes on its mobile network: no answer from the phone's address, the name does not resolve
    dns(False); lte(True)
    e = Emu(); e.p.stdin.write('open ' + restore + '\n'); e.p.stdin.flush(); t0 = time.time(); shown = None
    for _ in range(40):
        time.sleep(0.25)
        try:
            if e.js('(typeof window.tdState == "function" || location.protocol == "data:") && document.body ? 1 : 0') == '1': shown = time.time() - t0; break
        except Exception: pass
    check(name + ': on waking the page shows at once (not a spinner)', shown is not None and shown <= 4, 'shown %s · restored %s' % ((('%.1f s' % shown) if shown else 'NEVER'), restore[:30]))
    time.sleep(20)
    # joins the hotspot: the phone answers; the name may resolve only later
    lte(False); mock_up(); t1 = time.time(); ok = None; back = False
    while time.time() - t1 < 40:
        time.sleep(0.5)
        if not back and time.time() - t1 >= dns_back_after: dns(True); back = True
        try:
            if any(m.startswith('hello') for m in log()): ok = time.time() - t1; break
        except Exception: pass
    try: href = e.js('location.href')[:40]
    except Exception: href = '?'
    check(name + ': reaches the phone ≤ 10 s after joining the hotspot', ok is not None and ok <= 10, '%s · name back after %s s · on %s' % (('%.1f s' % ok) if ok else 'NEVER', dns_back_after, href))
    e.close(); mock_down()

try:
    case('A main page, name back at once', 'main', 0)
    case('B main page, name dead 30 s more', 'main', 30)
    case('C waiting page, name back at once', 'waiting', 0)
    case('D waiting page, name dead 30 s more', 'waiting', 30)
finally:
    lte(False); open('/etc/resolv.conf', 'w').write(RESOLV); subprocess.run("pkill -9 -f 'fakedns.py'", shell=True); stop.set(); mock_down()
print('SUMMARY %d/%d' % (sum(res), len(res))); sys.exit(0 if all(res) else 1)
