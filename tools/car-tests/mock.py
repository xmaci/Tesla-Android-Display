import asyncio, io, json, sys, time
from aiohttp import web
from PIL import Image, ImageDraw
import os
ROOT = os.path.join(os.path.dirname(os.path.abspath(__file__)), '..', '..', 'web', 'car')
log = []
state = {'w': 638, 'h': 710, 'ws': None}

def jpeg(n):
    im = Image.new('RGB', (state['w'], state['h']), (20, 40, 80))
    d = ImageDraw.Draw(im); d.rectangle([n % 300, 100, n % 300 + 80, 180], fill=(200, 200, 50)); d.text((20, 20), 'frame %d' % n, fill=(255, 255, 255))
    b = io.BytesIO(); im.save(b, 'JPEG', quality=60); return b.getvalue()

async def ws_handler(req):
    ws = web.WebSocketResponse(); await ws.prepare(req); state['ws'] = ws
    await ws.send_str('ver ' + state.get('ver', '2.0.0-alpha1'))
    async def ticker():
        while not ws.closed:
            await ws.send_str('st ' + json.dumps({'kind': 'MCU1', 'w': state['w'], 'h': state['h'], 'dpi': 200, 'fw': state['w'], 'fh': state['h'], 'sizes': 'xs,s,m', 'size': 's', 'scr': 'ok', 'fps': 10, 'cap': 20, 'kb': 30, 'enc': 8, 'block': 2, 'q': 35, 'streams': 1}))
            await asyncio.sleep(2)
    t = asyncio.ensure_future(ticker())
    async for m in ws:
        log.append(m.data)
        if m.data.startswith('hello'):
            await ws.send_str('top -')
    t.cancel(); return ws

async def mjpeg(req):
    r = web.StreamResponse(headers={'Content-Type': 'multipart/x-mixed-replace; boundary=tdframe'})
    await r.prepare(req); await r.write(b'--tdframe\r\n')
    n = 0
    try:
        while True:
            b = jpeg(n); n += 1
            await r.write(b'Content-Type: image/jpeg\r\nContent-Length: %d\r\n\r\n' % len(b) + b + b'\r\n--tdframe\r\n')
            await asyncio.sleep(0.1)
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
async def setver(req): state['ver'] = req.query['v']; return web.Response(text='ok')
async def index(req): return web.FileResponse(ROOT + '/index.html')

app = web.Application()
app.add_routes([web.get('/', index), web.get('/ws', ws_handler), web.get('/mjpeg', mjpeg), web.get('/panel', panel), web.get('/apps', apps),
    web.get('/icon/{tail:.*}', icon), web.get('/_log', logs), web.get('/_say', say), web.get('/_ver', setver), web.get('/_size', setsize), web.get('/_drop', drop), web.static('/', ROOT)])
web.run_app(app, host='127.0.0.1', port=7777, print=None)
