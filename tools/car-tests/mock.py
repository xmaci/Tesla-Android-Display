import asyncio, io, json, re, sys, time
from aiohttp import web
from PIL import Image, ImageDraw
import os
ROOT = os.path.join(os.path.dirname(os.path.abspath(__file__)), '..', '..', 'web', 'car')
log = []
state = {'w': 638, 'h': 710, 'ws': None, 'kind': 'MCU1', 'fps': 10, 'hang': False, 'stall': 0}
hits = {}
frames = {'sent': 0}

def picsig(im):
    """core/PictureSig.kt"""
    w, h = im.size; px = im.load(); out = ''
    for cy in range(4):
        for cx in range(4):
            t = 0
            for py in range(8):
                for qx in range(8):
                    c = px[((cx * 8 + qx) * 2 + 1) * w // 64, ((cy * 8 + py) * 2 + 1) * h // 64]; t += (c[0] * 3 + c[1] * 6 + c[2]) // 10
            out += '%02x' % (t // 64)
    return out
def picture(n):
    """state.pic: move (a map drives by) | still | blink (a small cursor) | other (a still screen, bright)"""
    p = state.get('pic', 'move'); W, H = state['w'], state['h']; k = n if p == 'move' else 0
    im = Image.new('RGB', (W, H), (20, 40, 80) if p != 'other' else (230, 230, 225))
    d = ImageDraw.Draw(im); d.rectangle([k * 5 % 300, 100, k * 5 % 300 + 180, 380], fill=(200, 200, 50))
    if p == 'move': d.text((20, 20), 'frame %d' % n, fill=(255, 255, 255))
    if p == 'blink' and n % 10 < 5: d.rectangle([301, 501, 303, 517], fill=(255, 255, 255))
    return im
def jpeg(n, stuck=False):
    """stuck: the bytes keep showing one picture while the fingerprint follows the real one = an <img> that stopped painting."""
    im = picture(n)
    if n % 5 == 0 and state.get('sigs', True): state['sig'] = picsig(im)
    if stuck: im = state['stuckpic']
    b = io.BytesIO(); im.save(b, 'JPEG', quality=60); return b.getvalue()

# Same rule as the phone (core/Access.kt): the page must pass it in both car browsers.
OWN = re.compile(r'(7\.7\.7\.8(\.sslip\.io|\.nip\.io)?|localhost|127\.0\.0\.1(\.sslip\.io)?)(:\d+)?$')
PUBLIC = ('/', '/index.html', '/style.css', '/app.js', '/ping', '/ping.gif', '/td.appcache', '/hop')
def foreign(req):
    o = req.headers.get('Origin')
    return not OWN.match(req.headers.get('Host', 'localhost')) or (o is not None and not (o.startswith('http://') and OWN.match(o[7:])))

PORTS = [7778, 8080, 7781, 7782]

async def ws_handler(req):
    ws = web.WebSocketResponse(); await ws.prepare(req); state['ws'] = ws
    await ws.send_str('ver ' + state.get('ver', '2.0.0-alpha1'))
    await ws.send_str('ports ' + ' '.join(map(str, PORTS)))
    async def ticker():
        while not ws.closed:
            if not state['hang']:
              await ws.send_str('st ' + json.dumps({'kind': state['kind'], 'w': state['w'], 'h': state['h'], 'dpi': 200, 'fw': state['w'], 'fh': state['h'], 'sizes': 'xs,s,m', 'size': 's', 'scr': 'ok', 'fps': 10, 'cap': 20, 'kb': 30, 'enc': 8, 'block': 2, 'q': 35, 'streams': 0 if state.get('nostream') else 1, 'mb': 7, **({'sig': state['sig']} if state.get('sig') else {})}))
            await asyncio.sleep(2)
    t = asyncio.ensure_future(ticker())
    async for m in ws:
        while state['hang']: await asyncio.sleep(0.1)   # a network that holds packets: delivered late, not lost
        log.append(m.data)
        if m.data.startswith('hello'):
            # Like the phone: the kind and picture limits come from the browser's user agent.
            if 'QtCarBrowser' in m.data: state.update(kind='MCU1', fps=10)
            else: state.update(kind='CHROMIUM', fps=30)
            await ws.send_str('top -')
    t.cancel(); return ws

async def mjpeg(req):
    if state.get('mjbad', 0) > 0: state['mjbad'] -= 1; return web.Response(status=500, text='bad')
    if state.get('mjend'): state['nostream'] = True; return web.Response(body=b'', content_type='multipart/x-mixed-replace')      # ends at once
    state['nostream'] = False
    r = web.StreamResponse(headers={'Content-Type': 'multipart/x-mixed-replace; boundary=tdframe'})
    await r.prepare(req); await r.write(b'--tdframe\r\n')
    n = 0; w, h = state['w'], state['h']; state['streamno'] = my = state.get('streamno', 0) + 1
    try:
        while True:
            if (state['w'], state['h']) != (w, h): break      # like the phone: a new size ends the stream
            while state['stall'] > time.time(): await asyncio.sleep(0.1)
            stuck = state.get('freeze') == my
            b = jpeg(n, stuck); n += 1; frames['sent'] += 1
            await r.write(b'Content-Type: image/jpeg\r\nContent-Length: %d\r\n\r\n' % len(b) + b + b'\r\n--tdframe\r\n')
            await asyncio.sleep(1.0 / state['fps'])
    except Exception: pass
    return r

APPS0 = [{'n': 'Waze', 'c': 'com.waze/com.waze.FreeMapAppActivity'}, {'n': 'YouTube', 'c': 'com.google.android.youtube/com.google.android.youtube.app.honeycomb.Shell$HomeActivity'}, {'n': 'Spotify', 'c': 'com.spotify.music/com.spotify.music.MainActivity'}]
APPS = APPS0 + [{'n': 'App %02d' % i, 'c': 'com.x.app%d/com.x.app%d.Main' % (i, i)} for i in range(60)]
async def panel(req): return web.json_response({'fav': APPS[:2], 'rec': APPS[2:5], 'bat': 77, 'chg': True, 'net': 'Wi-Fi'})
async def apps(req): return web.json_response(APPS)
ICON = io.BytesIO(); Image.new('RGB', (96, 96), (60, 160, 90)).save(ICON, 'PNG')
async def icon(req): return web.Response(body=ICON.getvalue(), content_type='image/png')
async def logs(req): return web.json_response(log)
async def say(req):
    await state['ws'].send_str(req.query['m']); return web.Response(text='ok')
async def setsize(req):
    state['w'] = int(req.query['w']); state['h'] = int(req.query['h']); return web.Response(text='ok')
async def drop(req):
    if state['ws'] is not None: await state['ws'].close()
    return web.Response(text='ok')
GIF = bytes([0x47,0x49,0x46,0x38,0x39,0x61,1,0,1,0,0x80,0,0,0,0,0,0xFF,0xFF,0xFF,0x21,0xF9,4,1,0,0,0,0,0x2C,0,0,0,0,1,0,1,0,0,2,2,0x44,1,0,0x3B])
HOP = '''<!DOCTYPE html><html><head><meta charset="utf-8"><title>TeslaDroid</title></head><body style="margin:0;background:#000;color:#9aa0a6;font:28px sans-serif;text-align:center"><div style="padding-top:35vh">TeslaDroid</div><script>setTimeout(function(){location.replace("http://"+location.hostname+":7777/")},400)</script></body></html>'''
async def hop(req): return web.Response(text=HOP, content_type='text/html')
async def pinggif(req): return web.Response(body=GIF, content_type='image/gif', headers={'Cache-Control': 'no-store', 'Access-Control-Allow-Origin': '*'})
async def manifest(req):
    import zlib; c = 0
    for f in ('index.html', 'style.css', 'app.js'): c = zlib.crc32(open(os.path.join(ROOT, f), 'rb').read(), c)
    return web.Response(text='CACHE MANIFEST\n# %x\nCACHE:\n/\n/style.css\n/app.js\nNETWORK:\n*\n' % c, content_type='text/cache-manifest', headers={'Cache-Control': 'no-cache'})
async def stats(req): return web.json_response({'hits': hits, 'frames': frames['sent'], 'kind': state['kind']})
async def sethang(req): state['hang'] = req.query.get('on', '1') == '1'; return web.Response(text='ok')
async def setmj(req):
    state['mjbad'] = int(req.query.get('bad', 0)); state['mjend'] = req.query.get('end') == '1'
    if req.query.get('dead') == '1': state['nostream'] = True
    return web.Response(text='ok')
async def setstall(req): state['stall'] = time.time() + float(req.query['s']); return web.Response(text='ok')
async def reset(req):
    log.clear(); hits.clear(); frames['sent'] = 0; state.update(hang=False, stall=0, mjbad=0, mjend=False, nostream=False, w=638, h=710); return web.Response(text='ok')
@web.middleware
async def count(req, handler):
    k = '/' + req.path.split('/')[1]; hits[k] = hits.get(k, 0) + 1
    if not req.path.startswith('/_') and req.path not in PUBLIC and foreign(req):
        print('REFUSED', req.path, req.headers.get('Host'), req.headers.get('Origin'), flush=True)
        return web.Response(status=403, text='refused')
    r = await handler(req)
    return r
async def cors(req, resp):
    o = req.headers.get('Origin')
    if o and not foreign(req) and 'Access-Control-Allow-Origin' not in resp.headers: resp.headers['Access-Control-Allow-Origin'] = o
async def setpic(req):
    if 'p' in req.query: state['pic'] = req.query['p']
    if req.query.get('freeze'): state['stuckpic'] = picture(3); state['freeze'] = state.get('streamno')      # this stream only: a new one is fine
    return web.Response(text='ok')
async def hold(req): await asyncio.sleep(600); return web.Response(text='')      # a connection never given back
async def setver(req): state['ver'] = req.query['v']; return web.Response(text='ok')
async def index(req): return web.FileResponse(ROOT + '/index.html')

app = web.Application(middlewares=[count])
app.on_response_prepare.append(cors)
app.add_routes([web.get('/', index), web.get('/ws', ws_handler), web.get('/mjpeg', mjpeg), web.get('/panel', panel), web.get('/apps', apps),
    web.get('/icon/{tail:.*}', icon), web.get('/_log', logs), web.get('/_say', say), web.get('/_ver', setver), web.get('/_pic', setpic), web.get('/_hold', hold), web.get('/_size', setsize), web.get('/td.appcache', manifest), web.get('/ping.gif', pinggif), web.get('/hop', hop), web.get('/_drop', drop), web.get('/_stats', stats), web.get('/_hang', sethang), web.get('/_stall', setstall), web.get('/_mj', setmj), web.get('/_reset', reset), web.static('/', ROOT)])
async def main():
    r = web.AppRunner(app); await r.setup()
    for p in [7777] + PORTS:
        try: await web.TCPSite(r, '127.0.0.1', p).start()
        except OSError as e:
            if p == 7777: raise
            print('port', p, e, flush=True)
    await asyncio.Event().wait()
asyncio.run(main())
