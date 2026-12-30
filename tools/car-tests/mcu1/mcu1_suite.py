"""MCU1 test set on QtWebKit: each scenario prints PASS/FAIL with details."""
import time, json, urllib.request, subprocess, sys
from drive import Emu
B = 'http://127.0.0.1:7777'
def get(p): return urllib.request.urlopen(B + p, timeout=5).read()
def log(): return json.loads(get('/_log'))
res = []
def check(name, ok, info=''):
    res.append((name, ok, info)); print(('PASS ' if ok else 'FAIL ') + name + ('  — ' + str(info) if info else ''), flush=True)
def since(n): return log()[n:]

get('/_reset'); get('/_ver?v=2.0.0-alpha1')   # a clean phone: no state left by an earlier suite
e = Emu(); e.open(B + '/'); time.sleep(3)
def center(sel):
    v = e.js('(function(){var el=%s; if(!el) return ""; var r=el.getBoundingClientRect(); return Math.round(r.left+r.width/2)+","+Math.round(r.top+r.height/2)+","+Math.round(r.width)+","+Math.round(r.height);})()' % sel)
    return [int(x) for x in v.split(',')] if v else None
def tap(sel, hold=0.08):
    c = center(sel)
    if not c or c[2] == 0: return False
    e.touch('begin', (0, c[0], c[1], 'p')); time.sleep(hold); e.touch('end', (0, c[0], c[1], 'r')); time.sleep(0.3); return True
def shown(id_): return e.js('(function(){var el=document.getElementById("%s"); return el? (el.offsetWidth>0 && getComputedStyle(el).display!="none")+"":"none";})()' % id_) == 'true'
def dockbtn(k): return 'document.querySelector(\'#dock [data-k="%s"]\')' % k

# 1. start
L = log()
hello = [m for m in L if m.startswith('hello')]
check('start: hello says MCU1 sizes', bool(hello) and ' 1160 ' in hello[0], hello[0][:60] if hello else 'no hello')
check('start: menu android sent (MCU1 default)', any(m.startswith('menu android') for m in L))
check('start: no JS errors', not e.console(), str(e.console()[:3]))
check('start: dock visible', shown('dock'))

# 2. tap on picture
get('/_say?m=top%20com.waze'); time.sleep(0.6)
n = len(log()); c = center('document.getElementById("mj")')
e.touch('begin', (0, c[0], c[1], 'p')); time.sleep(0.08); e.touch('end', (0, c[0], c[1], 'r')); time.sleep(0.4)
s = since(n); check('tap: t d + t u', any(m.startswith('t d') for m in s) and any(m.startswith('t u') for m in s), str(s[:4]))

# 3. drag one finger
n = len(log()); e.touch('begin', (0, c[0], c[1], 'p'))
for i in range(1, 10): e.touch('update', (0, c[0], c[1] + i * 20, 'm')); time.sleep(0.03)
e.touch('end', (0, c[0], c[1] + 180, 'r')); time.sleep(0.4)
s = since(n); check('drag: moves sent', sum(1 for m in s if m.startswith('t m')) >= 3, '%d moves' % sum(1 for m in s if m.startswith('t m')))

# 4. pinch
n = len(log()); cx, cy = c[0], c[1]
e.touch('begin', (0, cx - 60, cy, 'p')); time.sleep(0.05)
e.touch('update', (0, cx - 60, cy, 's'), (1, cx + 60, cy, 'p')); time.sleep(0.05)
for i in range(1, 8): e.touch('update', (0, cx - 60 - i * 15, cy, 'm'), (1, cx + 60 + i * 15, cy, 'm')); time.sleep(0.04)
e.touch('update', (0, cx - 165, cy, 's'), (1, cx + 165, cy, 'r')); time.sleep(0.05); e.touch('end', (0, cx - 165, cy, 'r')); time.sleep(0.5)
s = since(n); check('pinch: pd, moves, pu', any(m.startswith('mt pd') for m in s) and any(m.startswith('mt m') for m in s) and any(m.startswith('mt pu') for m in s))
# pinch with NO moves (what the car does)
n = len(log())
e.touch('begin', (0, cx - 60, cy, 'p')); time.sleep(0.05)
e.touch('update', (0, cx - 60, cy, 's'), (1, cx + 60, cy, 'p')); time.sleep(0.3)
e.touch('update', (0, cx - 165, cy, 's'), (1, cx + 165, cy, 'r')); time.sleep(0.05); e.touch('end', (0, cx - 165, cy, 'r')); time.sleep(0.5)
s = since(n); pu = [m for m in s if m.startswith('mt pu')]
check('pinch without moves: lift position sent', bool(pu) and pu[0].split()[3] != s[[m.startswith('mt pd') for m in s].index(True)].split()[3] if pu else False, str(pu))

# 5. dock: zoom buttons for Waze
check('dock: ＋/－ shown for Waze', center(dockbtn('zin')) is not None)
n = len(log()); tap(dockbtn('zin')); s = since(n); check('dock: ＋ sends zoom in', 'zoom in' in s, str(s))
time.sleep(0.7)
# 6. back / home / recents / settings
time.sleep(0.7); n = len(log()); tap(dockbtn('back')); s = since(n); check('dock: ◀ sends back key', any(m.startswith('k ') for m in s), str(s))
time.sleep(0.7); n = len(log()); tap(dockbtn('home')); s = since(n); check('dock: ● (Android menu) sends home', any(m.startswith('home') for m in s), str(s))
time.sleep(0.7); n = len(log()); tap(dockbtn('recents')); s = since(n); check('dock: ■ sends home recents', any(m.startswith('home recents') for m in s), str(s))
time.sleep(0.7); tap(dockbtn('set')); time.sleep(0.4); check('dock: ⚙ opens settings', shown('settings'))

# 7. settings: switch menu to page icons, status strip on
n = len(log())
tap('document.querySelector(\'#optMenu [data-v="page"]\')'); time.sleep(0.3)
s = since(n); check('settings: menu → page icons sent', any(m.startswith('menu page') for m in s), str(s))
tap('document.querySelector(\'#optStat [data-v="1"]\') || document.querySelector(\'#optStat [data-v="on"]\')'); time.sleep(2.5)
check('settings: status strip shows', shown('statbar'), e.js('document.getElementById("statbar").innerHTML').strip()[:80])
tap('document.getElementById("setClose")'); time.sleep(0.4); check('settings: close', not shown('settings'))

# 8. page icon menu
time.sleep(0.7); tap(dockbtn('home')); time.sleep(1.5)
check('page menu: opens', shown('menu'))
cnt = int(e.js('document.querySelectorAll("#grid [data-c]").length') or 0)
check('page menu: 18 icons per page + 2 favourites on MCU1', cnt == 20, '%d icons' % cnt)
e.js('var q=document.getElementById("q"); q.value="spot"; var ev=document.createEvent("Event"); ev.initEvent("input",true,true); q.dispatchEvent(ev); ev=document.createEvent("Event"); ev.initEvent("keyup",true,true); q.dispatchEvent(ev);'); time.sleep(0.6)
names = e.js('(function(){var a=document.querySelectorAll("#grid [data-c]"),r=[];for(var i=0;i<a.length;i++)r.push(a[i].getAttribute("data-c").split("/")[0]);return r.join(",");})()')
check('page menu: search filters', names == 'com.spotify.music', names[:80])
e.js('var q=document.getElementById("q"); q.value=""; var ev=document.createEvent("Event"); ev.initEvent("input",true,true); q.dispatchEvent(ev);'); time.sleep(0.4)
n = len(log()); tap('document.querySelector("#grid [data-c]")'); time.sleep(0.5)
s = since(n); check('page menu: tap icon launches', any(m.startswith('launch') for m in s), str(s[:3]))
time.sleep(1.6)

# 9. shape 16:9 from phone
get('/_say?m=' + urllib.request.quote('sh wide 1')); get('/_size?w=896&h=504'); time.sleep(2.5)
d = center('document.getElementById("mj")'); check('16:9: picture area landscape', d and d[2] > d[3], str(d))
get('/_say?m=' + urllib.request.quote('sh tall 0')); get('/_size?w=504&h=896'); time.sleep(2.5)
d = center('document.getElementById("mj")'); check('9:16: picture area portrait', d and d[3] > d[2], str(d))

# 9b. tile size picked on the phone's app screen → the page keeps it
# (QtWebKit here keeps no localStorage: read the size back from the «menu» message the page sends next)
for sel in ['#menu', '#recents']:
    e.js("(function(){var m=document.querySelector('%s'); if(m) m.style.display='none';})()" % sel)
get('/_say?m=' + urllib.request.quote('msize s')); time.sleep(0.8)
time.sleep(0.7); tap(dockbtn('set')); time.sleep(0.5)
n = len(log()); tap('document.querySelector(\'#optMenu [data-v="android"]\')'); time.sleep(0.5)
s = since(n); check('msize: page keeps the tile size from the phone', any(m.startswith('menu android s') for m in s), s[:3])
tap('document.getElementById("setClose")'); time.sleep(0.4)

# 10. connection drop → reconnect
n = len(log()); get('/_drop'); time.sleep(8)
s = since(n); check('drop: page reconnects (new hello)', any(m.startswith('hello') for m in s), str([m[:30] for m in s][:5]))

# 10b. the page itself stands still for 9 s (report 30.12): the same connection goes on, no reload, no new picture stream
time.sleep(4); n = len(log()); h0 = json.loads(get('/_stats'))['hits'].get('/mjpeg', 0)
try: e.js('(function(){setTimeout(function(){var t=new Date().getTime()+9000; while(new Date().getTime()<t){}},50); return 1;})()')
except Exception as x: print('js:', x)
time.sleep(16); s = since(n); h1 = json.loads(get('/_stats'))['hits'].get('/mjpeg', 0)
check('page hung 9 s: noticed by the page', any('page stood still' in m for m in s), [m for m in s if m.startswith('lg')][:4])
check('page hung 9 s: same connection, same picture stream', not any(m.startswith('hello') for m in s) and h1 == h0, '%d → %d streams · %s' % (h0, h1, [m[:20] for m in s if m.startswith('hello')]))

# 11. phone gone > 30 s → page opens itself anew, then reconnects when the phone is back
import os, signal
subprocess.run("pkill -9 -f '^python3 mock.py'", shell=True); t0 = time.time(); time.sleep(40)
subprocess.Popen('cd ' + os.path.dirname(os.path.abspath(__file__)) + '/.. && exec python3 mock.py >/tmp/mock2.out 2>&1', shell=True); time.sleep(12)
L = log(); check('phone back after 40 s: page connected again', any(m.startswith('hello') for m in L), str([m[:40] for m in L[:3]]))
check('phone back: no JS errors', not e.console(), str(e.console()[:3]))

print('\nSUMMARY %d/%d passed' % (sum(1 for r in res if r[1]), len(res)))
e.cmd('shot /tmp/mcu1_end.png'); e.close()
