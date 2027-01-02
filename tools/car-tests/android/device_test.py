"""Stability on a real Android system (emulator or a phone with adb): the helper's car screen and the whole app.
  python3 device_test.py <debug apk> [minutes of the soak]
A1  car screen, no touches, phone's screen timeout 15 s: the app on it must stay drawn (reports 13–19.12: blank after 60 s)
A2  phone put to sleep with the power key: the car screen comes back by itself
A3  the whole app: session, page, picture; connections dropped at random; the picture always comes back
A4  helper killed: the app says so and does not crash          A5  no crash of the app in the whole run"""
import base64, json, os, random, re, socket, struct, subprocess, sys, threading, time
PKG = 'com.xmaci.tesladroid'; APK = sys.argv[1]; SOAK = float(sys.argv[2]) if len(sys.argv) > 2 else 4
HOME = PKG + '/' + PKG + '.ui.CarHomeActivity'; FILM = PKG + '/' + PKG + '.dev.FilmActivity'
res = []
def check(n, ok, info=''): res.append(bool(ok)); print(('PASS ' if ok else 'FAIL ') + n + ('  — ' + str(info)[:400] if info != '' else ''), flush=True)
def adb(*a, timeout=60):
    try: return subprocess.run(['adb', *a], capture_output=True, text=True, timeout=timeout).stdout.strip()
    except subprocess.TimeoutExpired: return 'TIMEOUT'
def sh(c, timeout=60): return adb('shell', c, timeout=timeout)

def wait(ok, sec):
    t = time.time()
    while time.time() - t < sec and not ok(): time.sleep(0.3)
    return ok()

def lit(rgba, w, h):
    """Share of sampled pixels that are not (nearly) black."""
    n = 0; tot = 0
    for y in range(4, h, 16):
        for x in range(4, w, 16):
            k = (y * w + x) * 4; tot += 1
            if max(rgba[k], rgba[k + 1], rgba[k + 2]) > 60: n += 1
    return n / max(1, tot)

class Screen:
    """What the app does: the helper's «screen» connection."""
    def __init__(self, token, w=638, h=708, dpi=192, fps=20):
        self.s = socket.create_connection(('127.0.0.1', 17790), 5); self.s.settimeout(None)
        self.t0 = time.time(); self.frame = None; self.size = (w, h); self.nframes = 0; self.texts = []; self.top = '?'; self.alive = True
        self.s.sendall(('%s screen %d %d %d %d\n' % (token, w, h, dpi, fps)).encode()); threading.Thread(target=self._rd, daemon=True).start()
    def _n(self, n):
        b = bytearray()
        while len(b) < n:
            c = self.s.recv(min(1 << 20, n - len(b)))
            if not c: raise EOFError
            b += c
        return bytes(b)
    def _rd(self):
        try:
            while True:
                t, a, b, c = struct.unpack('>iiii', self._n(16))
                if t == 1: self.frame = self._n(c); self.size = (a, b); self.nframes += 1
                else:
                    x = self._n(a).decode(); self.texts.append((round(time.time() - self.t0, 1), x))
                    if x.startswith('top '): self.top = x.split(' ')[1]
        except Exception as e: self.alive = False; self.err = repr(e)
    def send(self, l):
        try: self.s.sendall((l + '\n').encode())
        except OSError as x: self.alive = False; self.err = repr(x)
    def lit(self): return round(lit(self.frame, *self.size), 3) if self.frame else -1
    def close(self):
        try: self.s.shutdown(socket.SHUT_RDWR)          # close alone waits for the reader thread
        except OSError: pass
        self.s.close()

def start_helper(token):
    sh('pkill -f tesladroid.helper.HelperMain'); time.sleep(1)
    path = [l for l in sh('pm path ' + PKG).splitlines() if 'base.apk' in l][0].split(':', 1)[1]
    # Exactly as the app starts it (HelperClient.start): on its own, so a dropped adb session does not end it.
    subprocess.Popen(['adb', 'shell', '(CLASSPATH=%s setsid nohup app_process /system/bin %s.helper.HelperMain %s >>/data/local/tmp/tesladroid-helper.log 2>&1 </dev/null &); echo launched; sleep 30' % (path, PKG, token)], stdout=subprocess.DEVNULL)
    for _ in range(60):
        time.sleep(0.5)
        try:
            with socket.create_connection(('127.0.0.1', 17790), 2) as s:
                s.settimeout(3); s.sendall((token + ' hello\n').encode()); r = s.recv(200).decode()
                if r.startswith('TDHELPER'): return r.strip()
        except Exception: pass
    return ''

adb('install', '-r', '-g', APK, timeout=300)
def tunnel(): adb('wait-for-device'); adb('forward', 'tcp:17790', 'tcp:7790'); adb('forward', 'tcp:17777', 'tcp:7777')
tunnel()
print('device: Android', sh('getprop ro.build.version.release'), 'SDK', sh('getprop ro.build.version.sdk'), '·', sh('dumpsys package %s | grep versionName' % PKG))
sh('settings put system screen_off_timeout 15000'); sh('svc power stayon false'); sh('input keyevent 224; wm dismiss-keyguard')
TOK = sh('run-as %s cat files/helper.token' % PKG)
if not re.fullmatch('[0-9a-f]{32}', TOK):
    TOK = os.urandom(16).hex(); sh("run-as %s sh -c 'mkdir -p files; echo %s > files/helper.token'" % (PKG, TOK))
h = start_helper(TOK); check('helper answers', h, h)
HELPER_PID = (re.search(r'pid=(\d+)', h) or [0, 0])[1]

def system(): return sh('pidof system_server; pidof surfaceflinger; pgrep -f tesladroid.helper.HelperMain').split()
def wait_quiet():
    """A cold emulator is still starting things for a minute or two (its launcher «is not responding»)."""
    for _ in range(40):
        if sh('getprop sys.boot_completed') == '1' and float((sh('cat /proc/loadavg') or '99').split()[0]) < 6: return
        time.sleep(5)
def adbd(): return sh('ps -A -o PID,STIME,NAME | grep adbd')
def why(s):
    print('   adbd before: %s · now: %s' % (ADBD, adbd())); print('   init/adbd:', sh('logcat -d -b all | grep -E " (init|adbd) *: " | grep -iE "adbd|usb|signal" | tail -n 25'))
    print('   screen socket alive %s %s · pids before %s now %s' % (s.alive, getattr(s, 'err', ''), PIDS, system()))
    print('   helper log:', ' | '.join(sh('tail -n 15 /data/local/tmp/tesladroid-helper.log').splitlines()))
    print('   about the helper:', sh('logcat -d -b all | grep -E "[ (:]%s[ ):,/]|lowmemorykiller|lmkd|PhantomProcess|HelperMain" | grep -v "Wifi" | tail -n 40' % (PIDS[3] if len(PIDS) > 3 else 'none'))[:6000])
    print('   crashes:', sh('logcat -d -b crash -t 60')[:3500]); print('   watchdog:', sh('logcat -d -b all | grep -iE "WATCHDOG|system_server.*died|Fatal signal|Force finishing|Unable to find activity|car-screen|TeslaDroid car" | tail -n 25')[:3500])

# ---- A1 / A2
if len(sys.argv) <= 3: wait_quiet()
PIDS = system(); ADBD = adbd()
def screen_checks():
    n0 = len(res)
    s = Screen(TOK); time.sleep(4); s.send('launch ' + HOME); wait(lambda: s.top == PKG and s.lit() > 0.01, 25)
    check('A1 car home opens on the car screen', s.top == PKG and s.lit() > 0.01, 'top %s lit %s · %s' % (s.top, s.lit(), s.texts[:3]))
    hist = []
    for i in range(11):
        time.sleep(10); hist.append((round(time.time() - s.t0), s.top.split('.')[-1], s.lit()))
    if s.top != PKG: why(s)
    check('A1 after 110 s without a touch (screen timeout 15 s) the app is still on and drawn', all(t == 'tesladroid' and l > 0.01 for _, t, l in hist), hist)
    sh('input keyevent 223'); time.sleep(14)
    s.send('launch ' + HOME) if s.top == '-' else None; time.sleep(6)
    check('A2 phone put to sleep: the car screen is drawn again within 20 s', s.top == PKG and s.lit() > 0.01, 'top %s lit %s · %s' % (s.top, s.lit(), s.texts[-5:]))
    n = s.nframes; s.send('t d 300 20'); s.send('t u 300 20'); wait(lambda: s.nframes > n, 10)
    alive = s.alive
    check('A2 it answers touches', s.nframes > n and s.alive, '%d new frames · %s' % (s.nframes - n, s.texts[-4:]))
    if s.nframes <= n: why(s); s.close(); time.sleep(3)
    return alive, n0
ok, n0 = screen_checks()
if not ok and system()[-2:] and str(HELPER_PID) in system():
    # The adb tunnel to the emulator broke (it does in its first minute); on a phone there is none. The helper lives: once more.
    print('NOTE the adb tunnel broke, the helper is alive: once more'); del res[n0:]; time.sleep(5); tunnel(); screen_checks()

if len(sys.argv) > 3: print('SUMMARY %d/%d passed' % (sum(res), len(res))); sys.exit(0 if all(res) else 1)

# ---- A11 a 30 fps video: each picture sent must move it by the same stretch (jerks, report 02.01)
def num(rgba, w, h):
    q = w / 12; y = int(h / 2 + q / 2); return sum((rgba[(y * w + int((i + .5) * q)) * 4] > 128) << i for i in range(12))
class Film(Screen):
    nums = None
    def __setattr__(self, k, v):
        object.__setattr__(self, k, v)
        if k == 'nframes' and self.nums is not None: self.nums.append(num(self.frame, *self.size))
try:
    s = Film(TOK, 448, 252, 120, 15); time.sleep(3); s.send('launch ' + FILM); time.sleep(8)
    for rate in (15, 10, 7.5, 5):
        s.send('fps %s' % rate); time.sleep(2); s.nums = []; time.sleep(8); n = s.nums; s.nums = None
        st = [(b - a) % 4096 for a, b in zip(n, n[1:])]; mode = max(set(st), key=st.count) if st else 0
        same = sum(x == mode for x in st) / max(1, len(st)); near = sum(abs(x - mode) <= 1 for x in st) / max(1, len(st)); src = [x for _, x in s.texts if x.startswith('src ')][-1:]
        check('A11 video at %s fps: even steps' % rate, len(st) > 8 * rate * 0.6 and near >= (0.85 if src and int(src[0].split()[1]) >= 28 else 0.7), 'step %d, %.0f %% the same, %.0f %% within one (the emulator itself misses some), %d pictures in 8 s, %s · %s' % (mode, same * 100, near * 100, len(n), src, st[:30]))
    s.send('fps 3'); time.sleep(1); s.send('launch ' + HOME); time.sleep(6); a = s.nframes; time.sleep(3)
    check('A11 the last picture before a standstill arrives', s.lit() > 0.01 and s.top == PKG, 'lit %s, %d more in 3 s' % (s.lit(), s.nframes - a)); s.close(); time.sleep(3)
except Exception as x: check('A11 video steps', False, repr(x))

# ---- A3 the whole app with a page like the MCU1 one
UA = 'Mozilla/5.0 (X11; GNU/Linux) AppleWebKit/601.1 (KHTML, like Gecko) Tesla QtCarBrowser Safari/601.1'
class Page:
    def __init__(self):
        self.hang = False; self.got = []; self.msgs = []; self.open = False; self.frames = 0; self.last_jpeg = b''; self.st = {}; self.top = '?'; self.last = time.time()
        self.w = socket.create_connection(('127.0.0.1', 17777), 5); self.w.settimeout(12)
        key = base64.b64encode(os.urandom(16)).decode()
        self.w.sendall(('GET /ws HTTP/1.1\r\nHost: 127.0.0.1:7777\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: %s\r\nSec-WebSocket-Version: 13\r\n\r\n' % key).encode())
        b = b''
        while b'\r\n\r\n' not in b:
            c = self.w.recv(1)
            if not c: raise EOFError('no handshake')
            b += c
        self.open = True; self.dead = threading.Event()
        self.send('hello 2 1160 1288 1 s s 0 1 ' + UA); self.send('menu android m')
        threading.Thread(target=self._ws, daemon=True).start(); threading.Thread(target=self._beat, daemon=True).start()
        self.m = socket.create_connection(('127.0.0.1', 17777), 5); self.m.settimeout(15)
        self.m.sendall(b'GET /mjpeg HTTP/1.1\r\nHost: 127.0.0.1:7777\r\n\r\n'); threading.Thread(target=self._mj, daemon=True).start()
    def send(self, t):
        d = t.encode(); mask = os.urandom(4); n = len(d)
        head = bytes([0x81, 0x80 | n]) if n < 126 else bytes([0x81, 0x80 | 126]) + struct.pack('>H', n)
        try: self.w.sendall(head + mask + bytes(x ^ mask[i % 4] for i, x in enumerate(d)))
        except OSError: self.open = False
    def _beat(self):
        n = 0
        while not self.dead.wait(0.28):                     # like the MCU1 page: a sign of life, and the lag once a second
            if self.hang: continue
            self.send('p'); n += 1
            if n % 4 == 0: self.send('load %d' % random.choice([5, 20, 60, 250, 400]))
    def _ws(self):
        f = self.w.makefile('rb')
        try:
            while True:
                b = f.read(2)
                if len(b) < 2: break
                n = b[1] & 127
                if n == 126: n = struct.unpack('>H', f.read(2))[0]
                elif n == 127: n = struct.unpack('>Q', f.read(8))[0]
                d = f.read(n).decode('utf8', 'replace'); self.last = time.time()
                if d.startswith('st '): self.st = json.loads(d[3:])
                elif d.startswith('top '): self.top = d.split(' ')[1]
                self.msgs.append(d)
        except Exception: pass
        self.open = False
    def _mj(self):
        f = self.m.makefile('rb')
        try:
            while True:
                l = f.readline()
                if not l: break
                m = re.match(rb'Content-Length: (\d+)', l)
                if m: f.readline(); self.last_jpeg = f.read(int(m[1])); self.frames += 1; self.got.append((time.time(), self.last_jpeg)); del self.got[:-400]
        except Exception: pass
        self.mj_dead = True
    def close(self, rude=False):
        self.dead.set()
        for k in (self.w, self.m):
            try:
                if rude: k.setsockopt(socket.SOL_SOCKET, socket.SO_LINGER, struct.pack('ii', 1, 0))
                k.shutdown(socket.SHUT_RDWR)
            except OSError: pass
            k.close()
def kb(p): return round(len(p.last_jpeg) / 1024, 1)

sh('settings put system screen_off_timeout 60000'); sh('input keyevent 224; wm dismiss-keyguard'); sh('logcat -c')
sh('appops set %s ACTIVATE_VPN allow' % PKG); sh('dumpsys deviceidle whitelist +' + PKG)
# Setup steps an emulator can't do (hotspot, Bluetooth, pairing): marked as done.
PREFS = "<?xml version='1.0' encoding='utf-8' standalone='yes' ?><map>" + ''.join('<boolean name="%s" value="true" />' % k for k in ('paired', 'dev_confirmed', 'bt_declined', 'hotspot_ok', 'car_seen')) + '<string name="car_kind">MCU1</string></map>'
sh('settings put global development_settings_enabled 1'); sh('settings put global hide_error_dialogs 1'); sh('am force-stop ' + PKG); open('/tmp/p.xml', 'w').write(PREFS); adb('push', '/tmp/p.xml', '/data/local/tmp/p.xml'); sh('chmod 644 /data/local/tmp/p.xml')
sh("run-as %s sh -c 'mkdir -p shared_prefs; cat /data/local/tmp/p.xml > shared_prefs/tesladroid.xml'" % PKG)
print('start:', adb('shell', 'am start -W --display 0 -n %s/.ui.MainActivity 2>&1' % PKG).replace('\n', ' | ')); time.sleep(8)
print('front:', sh('dumpsys activity activities | grep -E "ResumedActivity"').replace('\n', ' | '))
def tap_text(rx):
    sh('uiautomator dump /sdcard/u.xml', 30); x = sh('cat /sdcard/u.xml')
    for m in re.finditer(r'<node [^>]*?text="([^"]*)"[^>]*?bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', x):
        if re.search(rx, m[1]): sh('input tap %d %d' % ((int(m[2]) + int(m[4])) // 2, (int(m[3]) + int(m[5])) // 2)); return m[1]
    return None
def box(): return sh("run-as %s cat files/blackbox.log" % PKG)
started = None
for _ in range(5):
    tap_text(r'^Wait$'); started = tap_text(r'^▶? *(Старт|Start)'); time.sleep(14)
    if 'ready (by' in box(): break
p = None
for _ in range(10):
    try: p = Page(); break
    except Exception as x: err = x; time.sleep(2)
if p is None:
    check('A3 the session starts and the page connects', False, '%s · button %s' % (err, started)); print(box()[-3500:]); print('crash:', sh('logcat -d -b crash')[-1500:]); print('texts:', re.findall(r'text="([^"]+)"', sh('cat /sdcard/u.xml'))[:30])
else:
    time.sleep(12)
    check('A3 the session starts, the page connects, the picture comes', p.frames > 0 and p.st.get('scr') == 'ok' and p.top == PKG, 'frames %d · %s KB · top %s · %s' % (p.frames, kb(p), p.top, p.st))
    good = kb(p); end = time.time() + SOAK * 60; rounds = 0; bad = []; random.seed(7)
    # a quiet drive first: nobody touches the screen for 100 s
    time.sleep(100); quiet = (p.top, kb(p), good); f0 = p.frames; time.sleep(6)
    check('A3 100 s without a touch: the picture is still the app, not a blank screen', quiet[0] == PKG and quiet[1] > good * 0.5, 'top %s · %s KB, was %s KB' % quiet)
    check('A3 the picture stream stays alive on a still screen', p.frames > f0, '%d frames in 6 s' % (p.frames - f0))
    while time.time() < end:
        rounds += 1; how = random.choice(['polite', 'rude', 'fast', 'sleep', 'two', 'garbage'])
        if how == 'fast':
            for _ in range(6):
                try: Page().close(rude=True)
                except Exception: pass
        elif how == 'two':
            try: q = Page(); time.sleep(1); q.close()
            except Exception: pass
        elif how == 'sleep': sh('input keyevent 223')
        elif how == 'garbage':
            for g in (b'\x00\xff\x00', b'GET /ws HTTP/1.1\r\nUpgrade: websocket\r\n\r\n', b'POST / HTTP/1.1\r\n\r\n', b'GET /../../x HTTP/1.1\r\n\r\n'):
                try:
                    with socket.create_connection(('127.0.0.1', 17777), 3) as c: c.sendall(g)
                except OSError: pass
            for t in ('t', 'mt', 'k', 'launch', 'home', 'area', 'load x', 'zoom', ''): p.send(t)
        p.close(rude=(how == 'rude')); time.sleep(random.choice([0, 0.3, 3])); t0 = time.time(); p = None
        while time.time() - t0 < 25:
            try: p = Page(); break
            except Exception: time.sleep(0.5)
        ok = False
        while p and time.time() - t0 < 25:
            if p.open and p.frames > 0 and p.st.get('scr') == 'ok' and p.top == PKG and kb(p) > good * 0.5: ok = True; break
            time.sleep(0.5)
        if not ok: bad.append((how, p and (p.open, p.frames, p.top, kb(p), p.st.get('scr'))))
        if not p: break
        time.sleep(6)
    check('A3 soak: picture back within 25 s after every one of %d interruptions' % rounds, rounds >= 5 and not bad, bad or '%s min' % SOAK)
    if p: p.close()
    # ---- A12 a 30 fps video through the whole chain to the browser; then a browser that stands still
    try:
        import io; from PIL import Image
        def numb(j):
            im = Image.open(io.BytesIO(j)).convert('L'); W, H = im.size; q = W / 12
            return sum((im.getpixel((int((i + .5) * q), int(H / 2 + q / 2))) > 128) << i for i in range(12))
        p = Page(); time.sleep(6); p.send('launch ' + FILM); time.sleep(14); p.got.clear(); time.sleep(12); g = list(p.got)
        nums = [numb(j) for _, j in g]; st = [(b - a) % 4096 for a, b in zip(nums, nums[1:])]
        mode = max(set(st), key=st.count) if st else 0; same = sum(x == mode for x in st) / max(1, len(st)); near = sum(abs(x - mode) <= 1 for x in st) / max(1, len(st))
        check('A12 video to the browser: even steps', len(st) > 50 and near >= 0.8, 'step %d of 30 fps, %.0f %% the same, %.0f %% within one · %d pictures in 12 s · cap %s · %s' % (mode, same * 100, near * 100, len(g), p.st.get('cap'), st[:40]))
        p.hang = True; time.sleep(1); a = p.frames; time.sleep(1.2); b = p.frames; p.hang = False; time.sleep(1.5); c = p.frames
        check('A12 the page stands still: pictures do not pile up; it lives again: they go on', b - a <= 1 and c - b >= 5, '%d in 1.2 s of standing still, %d in 1.5 s after' % (b - a, c - b))
        time.sleep(3); cut = [l.split('stat', 1)[1][:60] + ' … ' + l.split(' src:', 1)[1] for l in box().splitlines() if ' src:' in l][-2:]; check('A12 the report says how the video went', any('/' in x for x in cut), cut)
        p.send('launch ' + HOME); time.sleep(3); p.close()
    except Exception as x: check('A12 video to the browser', False, repr(x))
    # ---- A9 the picture's fingerprint for the frozen-picture check
    try:
        p = Page(); time.sleep(8); g = p.st.get('sig', ''); p.close(); check('A9 fingerprint of the picture sent', len(g) == 32 and int(g, 16) >= 0, g)
    except Exception as x: check('A9 fingerprint of the picture sent', False, repr(x))
    # ---- A10 the browser stops taking the picture, the page goes on (report 01.01 18:56)
    try:
        p = Page(); time.sleep(4); sh('logcat -c')
        # A reader on the phone itself (the adb tunnel would take megabytes): nc whose output nobody reads.
        subprocess.Popen(['adb', 'shell', "(printf 'GET /mjpeg HTTP/1.1\\r\\nHost: 127.0.0.1:7777\\r\\n\\r\\n'; sleep 170) | toybox nc 127.0.0.1 7777 | sleep 170"], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        t0 = time.time(); hit = []
        while time.time() - t0 < 165 and not hit:
            time.sleep(3); p.send('home'); hit = [l[-130:] for l in box().splitlines() if 'takes no picture' in l]
        time.sleep(5); ok0 = p.st.get('streams') == 0 and p.open
        check('A10 stream nobody reads is closed, the page stays', bool(hit) and ok0, '%.0f s · %s · streams %s page %s' % (time.time() - t0, hit[:1], p.st.get('streams'), p.open)); p.close()
    except Exception as x: check('A10 stream nobody reads is closed, the page stays', False, repr(x))
    # ---- A7 foreign sites and heat
    def shake(h):
        with socket.create_connection(('127.0.0.1', 17777), 5) as c:
            c.settimeout(5); c.sendall(('GET /ws HTTP/1.1\r\n%sUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: AAAAAAAAAAAAAAAAAAAAAA==\r\n\r\n' % h).encode()); return c.recv(64).decode('latin1').split('\r')[0]
    try:
        a = shake('Host: 7.7.7.8.sslip.io:7777\r\nOrigin: http://evil.example\r\n'); b = shake('Host: evil.example\r\n'); c = shake('Host: 7.7.7.8:7777\r\nOrigin: http://7.7.7.8.sslip.io:7777\r\n')
        check('A7 a foreign site is refused, our page is not', '403' in a and '403' in b and '101' in c, (a, b, c))
        p = Page(); time.sleep(6); sh('cmd thermalservice override-status 4'); time.sleep(6); hot = p.st.get('cap'); note = any('Phone is hot' in m for m in p.msgs)
        sh('cmd thermalservice reset'); time.sleep(12); cool = p.st.get('cap')
        check('A7 hot phone: fewer frames and a word to the driver, back when it cools', hot is not None and hot <= 4 and note and cool > 4, (hot, note, cool)); p.close()
    except Exception as x: check('A7 foreign sites and heat', False, repr(x))
    # ---- A4
    try:
        p = Page(); time.sleep(5); sh('pkill -f tesladroid.helper.HelperMain'); time.sleep(15); gone = p.st.get('scr', '')
        h = start_helper(TOK); t0 = time.time(); ok = False
        while time.time() - t0 < 45:
            if p.open and p.st.get('scr') == 'ok' and p.top == PKG and p.frames: ok = True; break
            time.sleep(1)
        check('A4 helper died: the page is told', gone.startswith('✗'), gone)
        check('A4 helper back: the car screen comes back without touching anything', ok, '%.0f s · %s · top %s' % (time.time() - t0, p.st.get('scr'), p.top)); p.close()
    except Exception as x: check('A4 helper death', False, repr(x))
# ---- A6 start / stop / killed by Android
def wl(): return 'TeslaDroid:session' in sh('dumpsys power | sed -n "/Wake Locks: size/,/^$/p"')
def svc(): return 'ServiceRecord' in sh('dumpsys activity services %s/.session.SessionService' % PKG)
def cmd(act, by='app'): return sh("run-as %s am start-foreground-service --user 0 -n %s/.session.SessionService -a %s --es by %s 2>&1" % (PKG, PKG, act, by))
def answers():
    try:
        with socket.create_connection(('127.0.0.1', 17777), 3) as c:
            c.settimeout(3); c.sendall(b'GET /ping HTTP/1.1\r\n\r\n'); return b'TeslaDroid OK' in c.recv(400) + c.recv(400)
    except Exception: return False
if 'ready (by' in box():
    check('A6 the phone is kept awake for the whole session', wl())
    cmd('stop'); r = cmd('start'); t0 = time.time()                      # the Tesla is back while the session is stopping
    while time.time() - t0 < 60 and not (answers() and time.time() - t0 > 12): time.sleep(1)
    check('A6 a start that arrives while stopping is not lost', answers() and svc() and wl(), r[:120])
    cmd('stop'); time.sleep(15)
    check('A6 after Stop nothing is left: no service, no wake lock, no car address', not svc() and not wl() and '7.7.7.8' not in sh('ip addr') and not answers(), (svc(), wl()))
    cmd('start'); time.sleep(20); up = answers(); sh('run-as %s sh -c "kill -9 $(pidof %s)"' % (PKG, PKG)); time.sleep(40)
    check('A6 the app killed by Android with no Tesla near: nothing left hanging', up and not svc() and not wl() and '7.7.7.8' not in sh('ip addr'), (up, svc(), wl()))
    # nearly flat, no charger, no car page: the session ends by itself after two minutes
    cmd('start'); time.sleep(20); up = answers(); sh('cmd battery unplug; cmd battery set level 8'); t0 = time.time()
    while time.time() - t0 < 200 and svc(): time.sleep(5)
    took = time.time() - t0; sh('cmd battery reset')
    check('A8 battery 8 % and no car page: stops by itself, not at once', up and not svc() and 60 < took < 200, '%.0f s · %s' % (took, [l[-120:] for l in box().splitlines() if 'battery' in l][-1:]))
# ---- A13 the phone locked and dimmed by us: a touch on its own glass makes it readable (02.01)
def bright(): return sh('settings get system screen_brightness')
try:
    sh('input keyevent 224'); sh('wm dismiss-keyguard'); print('   pin:', sh('locksettings set-pin 1234')); sh('settings put system screen_brightness_mode 0'); sh('settings put system screen_brightness 180'); time.sleep(1)
    s = Screen(TOK); time.sleep(5); sh('input keyevent 223'); time.sleep(1); s.send('dim on'); time.sleep(4); d = bright(); print('   locked:', sh('dumpsys window | grep -iE "mKeyguardShowing|isKeyguardShowing|mDreamingLockscreen|showing=" | head -3').replace('\n', ' | '), '·', s.texts[-3:])
    check('A13 locked phone is dimmed', d == '1', d); s.nframes = 0
    adb('emu', 'event', 'mouse', '300', '900', '0', '1'); time.sleep(.2); adb('emu', 'event', 'mouse', '300', '900', '0', '0'); time.sleep(3); b = bright()
    log = sh('tail -n 9 /data/local/tmp/tesladroid-helper.log'); check('A13 a touch gives the brightness back while still locked', b == '180', '%s · %s' % (b, log[-500:]))
    time.sleep(36); e = bright(); print('   log:', sh('tail -n 6 /data/local/tmp/tesladroid-helper.log').replace('\n', ' | ')); check('A13 left alone for 30 s, still locked: dimmed again', e == '1', e)
    s.close(); time.sleep(4); g = bright(); check('A13 after the session the brightness is as it was', g == '180', g)
except Exception as x: check('A13 dimmed phone', False, repr(x))
finally: print('   pin:', sh('locksettings clear --old 1234')); sh('input keyevent 224'); sh('wm dismiss-keyguard'); time.sleep(2)

b = box(); crash = [l for l in b.splitlines() if ' crash ' in l]; fatal = [l for l in sh('logcat -d -b crash').splitlines() if PKG in l]
check('A5 the app never crashed', not crash and not fatal, (crash + fatal)[:3])
th = sh('ls /proc/$(pidof %s)/task | wc -l' % PKG); check('A5 no thread pile-up', th.isdigit() and int(th) < 90, th + ' threads')
if not all(res): print('--- black box'); print('\n'.join(l.split('\t', 1)[-1] for l in b.splitlines()[-90:])); print('--- helper'); print(sh('tail -n 40 /data/local/tmp/tesladroid-helper.log'))
print('SUMMARY %d/%d passed' % (sum(res), len(res))); sys.exit(0 if all(res) else 1)
