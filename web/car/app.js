/*
 * TeslaDroid v2 — the car page. Plain ES5 (MCU1's QtCarBrowser is WebKit 601: no let/const/arrows).
 *
 * The picture is an MJPEG stream in an <img> (/mjpeg): the browser decodes and paints it natively, with no
 * JavaScript per frame. Everything else goes over one WebSocket (/ws), text messages "<type> <args…>"
 * (Proto.Car on the phone):
 *   page → phone: hello, area, t, mt, k, launch, load, lg, p, report
 *   phone → page: ver, st, top, apps, note
 */
(function () {
  'use strict';

  var PROTO = 2;
  var mcu1 = navigator.userAgent.indexOf('QtCarBrowser') >= 0;
  var $ = function (id) { return document.getElementById(id); };
  var wrap = $('wrap'), mj = $('mj'), dock = $('dock'), msg = $('msg'), note = $('note');
  var ws = null, retry = null, lastMsgAt = 0, openingAt = 0, closedAt = 0, appVer = '';
  var state = {}, top = '', frameW = 0, frameH = 0, mjOn = false;

  function now() { return (window.performance && performance.now) ? performance.now() : new Date().getTime(); }
  function store(k, v) { try { localStorage.setItem('td2_' + k, v); } catch (e) {} }
  function load(k, d) { try { return localStorage.getItem('td2_' + k) || d; } catch (e) { return d; } }
  function esc(t) { return String(t).replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/"/g, '&quot;'); }
  function send(t) { if (ws && ws.readyState === 1) { try { ws.send(t); return true; } catch (e) {} } return false; }
  function lg(t) { send('lg ' + t); }

  // ---------- settings (kept in the car browser) ----------
  var set = {
    size: load('size', ''),                        // '' = the phone's default for this car
    scale: load('scale', 'm'),
    fit: mcu1 ? '0' : load('fit', '1'),            // 1 = stretch to fill, 0 = pixel for pixel. MCU1: always 1:1 (stretching costs its painter)
    dock: load('dock', 'auto'),
    shape: mcu1 ? load('shape', '1') : '0',        // MCU1: car-screen shape by app (Waze 9:16, video 16:9)
    stat: load('stat', '0'),                       // status strip over the picture: fps, size, lag
    // App menu: android = the phone draws an Android app screen ON the car screen (light for MCU1), page = this page
    // draws the icons. Tile size of the Android screen: l = big (MCU1's small screen), m, s = compact (MCU2/3).
    menu: load('menu', mcu1 ? 'android' : 'page'),
    hsize: load('hsize', mcu1 ? 'l' : 'm')
  };

  // One action per real tap: MCU1 delivers touchend + an emulated click (sometimes late); a finger that moved
  // more than 14 px was scrolling.
  var tx0 = 0, ty0 = 0, moved = false;
  // Chromium (MCU2/3) treats touch listeners on the document as passive and ignores preventDefault, so the browser
  // scrolled and zoomed the page under the fingers (MCU2 emulator 17.12). Ask for an active listener where the
  // browser knows the option; MCU1's old WebKit takes a plain boolean (an object there would mean capture).
  // A newer page was fetched into the car's kept copy (Application Cache): use it now.
  try {
    var ac = window.applicationCache;
    if (ac) {
      ac.addEventListener('updateready', function () { try { ac.swapCache(); } catch (e) {} lg('page updated in the car cache: reloading'); location.reload(); }, false);
      ac.addEventListener('cached', function () { lg('page kept in the car cache'); }, false);
      ac.addEventListener('error', function () { lg('car cache: error (no phone or not supported)'); }, false);
    }
  } catch (e) {}
  var passiveOk = false;
  try { var po = Object.defineProperty({}, 'passive', { get: function () { passiveOk = true; return false; } }); window.addEventListener('tdprobe', null, po); window.removeEventListener('tdprobe', null, po); } catch (e) {}
  function active(capture) { return passiveOk ? { passive: false, capture: !!capture } : !!capture; }
  document.addEventListener('touchstart', function (e) { var t = e.touches && e.touches[0]; if (t) { tx0 = t.clientX; ty0 = t.clientY; moved = false; } }, true);
  document.addEventListener('touchmove', function (e) { var t = e.touches && e.touches[0]; if (t && (Math.abs(t.clientX - tx0) > 14 || Math.abs(t.clientY - ty0) > 14)) { moved = true; } }, true);
  function onTap(el, fn, gap) {
    var last = -10000;
    function fire(e) {
      if (e.type === 'touchend' && moved) { return; }
      e.preventDefault();
      var n = new Date().getTime(); if (n - last < (gap || 400)) { return; }
      last = n; fn(e);
    }
    el.addEventListener('touchend', fire, false);
    el.addEventListener('click', fire, false);
  }
  /** Taps on child buttons of [box] carrying data-c (app) or data-k (key). */
  function onTapIn(box, fn) {
    onTap(box, function (e) {
      var el = e.target;
      while (el && el !== box && el.tagName !== 'BUTTON') { el = el.parentNode; }
      if (el && el !== box) { fn(el); }
    }, 350);
  }

  // ---------- layout ----------
  function dockSide() {
    if (set.dock !== 'auto') { return set.dock; }
    // Old Model S/X (MCU1/MCU2): the browser is squarish or tall → bottom; wide screens → left.
    return window.innerWidth < window.innerHeight * 1.35 ? 'bottom' : 'left';
  }
  function layout() {
    var side = dockSide();
    dock.className = side === 'bottom' ? 'flat' : 'side ' + side;
    wrap.style.left = side === 'left' ? '88px' : '0';
    wrap.style.right = side === 'right' ? '88px' : '0';
    wrap.style.bottom = side === 'bottom' ? '84px' : '0';
    var sheets = ['menu', 'recents', 'settings'];        // over the picture, never over the dock
    for (var i = 0; i < sheets.length; i++) {
      var st = $(sheets[i]).style; st.left = wrap.style.left; st.right = wrap.style.right; st.bottom = wrap.style.bottom;
    }
    place();
    areaSoon();
  }
  /** Picture: stretched to fit the area (keeping its shape), or pixel for pixel. */
  function place() {
    var aw = wrap.clientWidth, ah = wrap.clientHeight, fw = frameW || state.fw || state.w || aw, fh = frameH || state.fh || state.h || ah;
    var sc = set.fit === '1' ? Math.min(aw / fw, ah / fh) : 1;
    var w = Math.floor(fw * sc), h = Math.floor(fh * sc);
    mj.style.width = w + 'px'; mj.style.height = h + 'px';
    mj.style.left = Math.floor((aw - w) / 2) + 'px';
    mj.style.top = Math.max(0, Math.floor((ah - h) / 2)) + 'px';
  }
  window.onresize = layout;

  // Browser area → phone (debounced: full screen video fired 20 resizes in half a second).
  var areaSent = '', areaTimer = null;
  function areaMsg() { return wrap.clientWidth + ' ' + wrap.clientHeight + ' ' + (set.size || '-') + ' ' + set.scale + ' ' + set.fit + ' ' + set.shape; }
  function areaSoon() {
    if (areaTimer) { clearTimeout(areaTimer); }
    areaTimer = setTimeout(function () { areaTimer = null; var a = areaMsg(); if (a !== areaSent && send('area ' + a)) { areaSent = a; } }, 600);
  }

  // ---------- picture ----------
  function startMj() { mjOn = true; mj.style.display = 'block'; mj.src = base() + '/mjpeg?t=' + new Date().getTime(); }
  function stopMj() {
    // src = '' may leave old WebKit loading the hidden stream: a tiny inline image replaces it.
    mjOn = false; mj.src = 'data:image/gif;base64,R0lGODlhAQABAIAAAAAAAP///ywAAAAAAQABAAACAUwAOw==';
  }
  // A broken stream (decode error, dropped connection): reopen it, at most every 2 s.
  var mjErrAt = 0;
  mj.onerror = function () {
    if (!mjOn) { return; }
    var t = new Date().getTime(); if (t - mjErrAt < 2000) { return; } mjErrAt = t;
    lg('picture stream error: reopened');
    setTimeout(function () { if (mjOn) { startMj(); } }, 500);
  };
  mj.onload = function () {
    if (mj.naturalWidth > 1 && (mj.naturalWidth !== frameW || mj.naturalHeight !== frameH)) { frameW = mj.naturalWidth; frameH = mj.naturalHeight; place(); }
  };

  // Stuck-picture check, LOG ONLY: the phone resends a still screen every 2 s and small changes (a blinking
  // cursor) do not show in a 16×16 probe, so reopening the stream on "no change" (alpha1–18) restarted a healthy
  // stream and made MCU1 stutter (report 13.12). The picture is reopened only on a new connection.
  var probe = document.createElement('canvas'); probe.width = 16; probe.height = 16;
  var pctx = probe.getContext('2d'), lastSig = -1, sameFor = 0, probeOk = true, restarts = 0, pictureAt = now(), stuckLogged = false;
  setInterval(function () {
    if (!mjOn || !probeOk || !mj.naturalWidth) { return; }
    var sig = 0;
    try {
      pctx.drawImage(mj, 0, 0, 16, 16);
      var d = pctx.getImageData(0, 0, 16, 16).data;
      for (var i = 0; i < d.length; i += 4) { sig = (sig * 31 + d[i] * 7 + d[i + 1] * 3 + d[i + 2]) | 0; }
    } catch (e) { probeOk = false; return; }
    if (sig !== lastSig) { sameFor = 0; pictureAt = now(); stuckLogged = false; }
    else if (++sameFor >= 8 && (state.fps || 0) >= 5 && touchedRecently() && !stuckLogged) {
      stuckLogged = true; lg('picture unchanged ' + (sameFor * 2.5).toFixed(0) + ' s after a touch, phone sends ' + state.fps + ' fps');
    }
    lastSig = sig;
  }, 2500);

  // MCU1 pacing: how late a 100 ms timer fires = how busy the page is; the phone follows with its frame rate.
  if (mcu1) {
    var lagMax = 0, lagSent = now();
    (function loop() {
      var expect = now() + 100;
      setTimeout(function () {
        var t = now(), late = t - expect;
        if (late > lagMax) { lagMax = late; }
        if (t - lagSent >= 1000) { send('load ' + Math.round(lagMax)); lagMax = 0; lagSent = t; }
        loop();
      }, 100);
    })();
  }

  // ---------- connection ----------
  // After the car wakes, MCU1's browser can keep showing a snapshot of the tab from the last trip (the old picture,
  // «Reconnecting…») while this page runs underneath and takes frames (report 18.12 22:08). Make it paint: a tiny
  // style change on the whole page, at start and again for the first 30 s, and say what the browser reports.
  var nudges = 0;
  function nudge() {
    var r = document.documentElement;
    r.style.outline = (nudges % 2) ? '0 solid transparent' : '0 dotted transparent';
    r.style.opacity = (nudges % 2) ? '1' : '0.999';
    try { window.scrollTo(0, 0); } catch (e) {}
    nudges++;
    if (nudges < 16) { setTimeout(nudge, 2000); }
  }
  setTimeout(nudge, 300);
  function vis() { return 'visible ' + (document.hidden === undefined ? '?' : !document.hidden) + ' focus ' + (document.hasFocus ? document.hasFocus() : '?'); }
  document.addEventListener('visibilitychange', function () { lg('tab ' + vis()); }, false);
  // Who reloads the page? Our own reloads log a reason first; a page start with no reason before it = the browser or a person.
  window.addEventListener('beforeunload', function () { lg('page leaving · ' + vis()); }, false);
  window.addEventListener('pageshow', function (e) { lg('pageshow persisted ' + (e && e.persisted) + ' · ' + vis()); }, false);
  function hello() {
    var ua = navigator.userAgent.replace(/[^A-Za-z0-9_.()\/ ;-]/g, '').slice(0, 160);
    areaSent = areaMsg();
    send('hello ' + PROTO + ' ' + wrap.clientWidth + ' ' + wrap.clientHeight + ' ' + (window.devicePixelRatio || 1) + ' ' +
      (set.size || '-') + ' ' + set.scale + ' ' + set.fit + ' ' + set.shape + ' ' + ua);
    send('menu ' + set.menu + ' ' + set.hsize);
    lg('page start · ' + vis() + ' · from ' + (window.applicationCache && window.applicationCache.status === 1 ? 'car cache' : 'network'));
    if (closedAt) { lg('reconnected after ' + ((now() - closedAt) / 1000).toFixed(1) + ' s'); closedAt = 0; }
  }
  function drop(why) {
    var old = ws; ws = null;
    if (old) { old.onopen = old.onclose = old.onmessage = old.onerror = null; try { old.close(); } catch (e) {} }
    if (!closedAt) { closedAt = now(); }
    showMsg('Перепідключення… · Reconnecting… (' + why + ')');
    connect();
  }
  // The car browser can get stuck on the name 7.7.7.8.sslip.io after its Wi‑Fi changes (reports 13.12: not one request
  // reached the phone; opening another site and then the address again helped). So every other attempt goes to the
  // plain address 7.7.7.8 (no name lookup), and after 30 s without the phone the page is opened anew.
  var ipm = /^(\d+\.\d+\.\d+\.\d+)\.sslip\.io$/.exec(location.hostname);
  var ipHost = ipm ? ipm[1] + (location.port ? ':' + location.port : '') : '';
  var host = location.host, tries = 0, failSince = 0, via = '', probing = false;
  function base() { return host === location.host ? '' : 'http://' + host; }
  // MCU1: when the phone is gone (the person left the car), the tab moves to a small waiting page that lives in its own
  // address (a data: URL) and needs no network. When the car wakes, the browser restores that page — at once, even
  // before the car joins the hotspot — and it opens TeslaDroid as soon as the phone answers. Without it the browser
  // restored this page over the car's mobile network, where the phone never answers: a white page that stayed white
  // after the car joined the hotspot (reports 16–17.12). MCU1 opens no bare IP, so the waiting page asks by name.
  function toWaiting() {
    var u = location.protocol + '//' + location.host + '/';
    var html = '<!DOCTYPE html><html><head><meta charset="utf-8"><title>TeslaDroid</title></head>' +
      '<body style="margin:0;background:#000;color:#9aa0a6;font:28px sans-serif;text-align:center">' +
      '<div style="padding-top:35vh">TeslaDroid</div><div id="s" style="font-size:20px;margin-top:16px">' +
      '\u0427\u0435\u043a\u0430\u044e \u043d\u0430 \u0442\u0435\u043b\u0435\u0444\u043e\u043d \u00b7 Waiting for the phone</div>' +
      // Each try is cancelled after 1.5 s: a request sent while the car is still on its mobile network is never
      // answered, and the browser's few connections per host stayed used up by them after the car joined the hotspot
      // (report 19.12 16:34–16:39: 4 minutes with not one request; emulator N11). Tries alternate the name and the plain
      // address: after the car changes network its name lookups can hang for minutes (photo 19.12 17:30, emulator N12),
      // and an answer on the plain address is enough — the page itself opens from the car's kept copy.
      '<script>var u="' + u + '",h=["' + u + '"' + (ipHost ? ',"http://' + ipHost + '/"' : '') + '],n=0,d=0;(function t(){if(d)return;' +
      'var x=new XMLHttpRequest(),b=h[n%h.length];' +
      'x.onreadystatechange=function(){if(x.readyState===4&&x.status===200&&!d){d=1;location.replace(u)}};' +
      'try{x.open("GET",b+"ping.gif?"+(+new Date()),true);x.send()}catch(e){}n++;' +
      'setTimeout(function(){if(x.readyState!==4){x.onreadystatechange=null;try{x.abort()}catch(e){}}},1500);setTimeout(t,1000)})();</scr' + 'ipt></body></html>';
    lg('phone gone 20 s: waiting page');
    try { if (ws) { ws.onclose = null; ws.close(); } } catch (e) {}
    location.replace('data:text/html;charset=utf-8,' + encodeURIComponent(html));
  }
  function connect() {
    if (retry) { clearTimeout(retry); retry = null; }
    openingAt = now(); lastMsgAt = 0;
    var t = now();
    if (!failSince) { failSince = t; }
    // Never leave the page while the phone does not answer: a page opened anew then is the browser's error page,
    // with none of this code, and it stays dead when the phone comes back (MCU1 emulator 17.12 — the «only another
    // site helps» hang). Only when the phone answers a plain request but the socket still won't open is the page
    // opened anew.
    if (tries > 0 && t - failSince > 20000 && !probing) {
      var p = { xhr: null, timer: null };
      probing = p;

      var finishProbe = function (timedOut) {
        if (probing !== p) { return false; }
        probing = null;
        if (p.timer !== null) { clearTimeout(p.timer); p.timer = null; }
        if (timedOut) {
          try { if (p.xhr) { p.xhr.abort(); } } catch (e) {}
          if (mcu1 && failSince && now() - failSince > 20000) { toWaiting(); }
        }
        return true;
      };

      try {
        p.xhr = new XMLHttpRequest();
        p.xhr.open('GET', base() + '/panel?probe=' + t, true);
        try { p.xhr.timeout = 3000; } catch (unsupported) {}
        p.xhr.onload = function () {
          if (!finishProbe(false)) { return; }
          if (p.xhr.status === 200 && (!ws || ws.readyState !== 1)) {
            lg('phone answers, socket does not: opening the page anew');
            location.replace(location.protocol + '//' + location.host + '/');
          }
        };
        p.xhr.onerror = p.xhr.ontimeout = function () { finishProbe(true); };
        p.timer = setTimeout(function () { finishProbe(true); }, 3500);
        p.xhr.send();
      } catch (e) {
        finishProbe(false);
      }
    }
    // Two tries of three go to the plain address: a name lookup can hang for minutes after the car changes network (N12).
    var h = (ipHost && tries % 3 !== 0) ? ipHost : location.host; tries++;
    try { ws = new WebSocket('ws://' + h + '/ws'); } catch (e) { schedule(); return; }
    ws.onopen = function () {
      if (probing) {
        var activeProbe = probing;
        probing = null;
        if (activeProbe.timer !== null) { clearTimeout(activeProbe.timer); }
        try { if (activeProbe.xhr) { activeProbe.xhr.abort(); } } catch (e) {}
      }
      lastMsgAt = now(); showMsg('');
      if (host !== h || tries > 1) { via = (h === ipHost ? 'plain address ' : 'name ') + h + ' after ' + tries + ' tries'; }
      host = h; tries = 0; failSince = 0;
      hello();
      if (via) { lg('connected via ' + via); via = ''; }
      startMj();          // (re)open the picture on every connection: the old stream may be dead too
      loadPanel();
    };
    ws.onclose = function () { if (!closedAt) { closedAt = now(); } showMsg('Немає зв’язку з телефоном · Phone disconnected'); schedule(); };
    ws.onerror = function () {};
    ws.onmessage = onMessage;
  }
  function schedule() { if (!retry) { retry = setTimeout(connect, 500); } }
  window.tdState = function () { return 'tries ' + tries + ' failFor ' + (failSince ? now() - failSince : 0) + ' ws ' + (ws ? ws.readyState : '-') + ' retry ' + (retry ? 1 : 0) + ' opening ' + (now() - openingAt) + ' lastMsg ' + (lastMsgAt ? now() - lastMsgAt : 0) + ' ticks ' + ticks; };
  var ticks = 0;
  // The phone sends its state every 2 s: 7 s of silence = a dead connection (car slept, Wi‑Fi reconnected).
  setInterval(function () {
    ticks++;
    if (!ws) { return; }
    var t = now();
    if (ws.readyState === 1 && lastMsgAt && t - lastMsgAt > 7000) { drop('phone silent'); }
    else if (ws.readyState === 0 && t - openingAt > (mcu1 ? 4000 : 2500)) { drop('connect timeout'); }
    else if (ws.readyState === 1) { send('p'); }
  }, 2000);
  window.addEventListener('online', function () { if (!ws || ws.readyState !== 1) { lg('network back'); drop('network back'); } }, false);

  function onMessage(ev) {
    lastMsgAt = now();
    var d = String(ev.data), sp = d.indexOf(' '), type = sp < 0 ? d : d.substr(0, sp), arg = sp < 0 ? '' : d.substr(sp + 1);
    if (type === 'st') {
      try { state = JSON.parse(arg); } catch (e) { return; }
      showStats();
      if (state.fw && (state.fw !== frameW || state.fh !== frameH)) {
        // A new picture size in the middle of the MJPEG stream breaks MCU1's <img> (report 13.12: a black box
        // with a white frame after 16:9 — the alpha1–18 «stuck» restart used to hide it): reopen the stream.
        var resized = frameW > 0;
        frameW = state.fw; frameH = state.fh; place();
        if (resized && mjOn) { lg('picture size ' + frameW + 'x' + frameH + ': stream reopened'); startMj(); }
      }
      if (state.scr && state.scr !== 'ok' && state.scr.charAt(0) === '✗') { showMsg('Екран авто · Car screen: ' + state.scr); }
      else if (msg.innerHTML.indexOf('Екран авто') === 0) { showMsg(''); }
    } else if (type === 'ver') {
      if (!appVer) { appVer = arg; $('ver').innerHTML = 'TeslaDroid ' + esc(arg) + (mcu1 ? ' · MCU1' : ''); }
      else if (appVer !== arg) { lg('app updated ' + appVer + ' → ' + arg + ': reloading'); setTimeout(function () { location.reload(); }, 300); }
    } else if (type === 'top') {
      var was = top; top = arg.split(' ')[0];
      if ((MAPS[was] ? 1 : 0) !== (MAPS[top] ? 1 : 0)) { drawDock(); }
      if (note.innerHTML.indexOf('Відкриваю') === 0) { note.style.display = 'none'; }
      // Nothing open on the car screen: show the app menu instead of a black screen.
      if (set.menu === 'page' && top === '-' && was !== '-' && !anySheet()) { openMenu(true); }   // android: the phone opens its app screen
      if (top !== '-' && menuAuto) { closeSheets(); }
    } else if (type === 'sh') {
      var sp2 = arg.split(' '), nv = sp2[1] === '1';
      if (sp2[0] !== shapeInfo.s || nv !== shapeInfo.v) { shapeInfo.s = sp2[0]; shapeInfo.v = nv; drawDock(); }
    } else if (type === 'apps') { loadPanel(); }
    // Tile size picked in the phone's app screen: keep it here too, so the next «menu» says the same.
    else if (type === 'msize') { if (/^[lms]$/.test(arg)) { set.hsize = arg; store('hsize', arg); if ($('settings').style.display === 'block') { buildSettings(); } } }
    else if (type === 'note') { showNote(arg); }
  }

  function showMsg(t) { msg.innerHTML = esc(t); msg.style.display = t ? 'block' : 'none'; }
  var noteTimer = null;
  function showNote(t) {
    note.innerHTML = esc(t); note.style.display = 'block';
    if (noteTimer) { clearTimeout(noteTimer); }
    noteTimer = setTimeout(function () { note.style.display = 'none'; }, t.charAt(0) === '✗' ? 12000 : 6000);
  }
  onTap(note, function () { note.style.display = 'none'; });

  function showStats() {
    var s = state;
    var bar = $('statbar');
    bar.style.display = set.stat === '1' ? 'block' : 'none';
    if (set.stat === '1') {
      bar.innerHTML = esc((s.fps || 0) + ' fps · max ' + (s.cap || 0) + ' · ' + (s.fw || 0) + '×' + (s.fh || 0) + ' · ' + (s.kb || 0) + ' KB · lag ' + (s.lag || 0) + ' ms · enc ' + (s.enc || 0) + ' ms' +
        (s.scr && s.scr !== 'ok' ? ' · ' + s.scr : ''));
    }
    $('stats').innerHTML = esc((s.kind || '?') + ' · екран · screen ' + (s.fw || 0) + '×' + (s.fh || 0) + ' (' + s.dpi + ' dpi) · ' +
      (s.fps || 0) + ' fps (max ' + (s.cap || 0) + ') · ' + (s.kb || 0) + ' KB · encode ' + (s.enc || 0) + ' ms · wait ' + (s.block || 0) +
      ' ms · q' + (s.q || 0) + ' · ' + (s.scr || '') + (restarts ? ' · ↻' + restarts : ''));
    if (s.sizes) { buildSizes(s.sizes.split(','), s.size); }
  }

  // ---------- touch on the picture ----------
  // Positions are 0..1 of the picture. Two fingers: 'mt <pd|m|pu> <idx> x0 y0 x1 y1', pointer 0 = first finger.
  var moveGap = mcu1 ? 50 : 20, lastMove = 0, touching = false, fingers = [], lastTouchT = 0;
  var pinchLogged = 0, pairMoves = 0, pairEvents = 0, lastPairTouches = 0, gestures = 0, allMoves = 0, minT = 9, maxT = 0;
  function touchedRecently() { return now() - lastTouchT < 15000; }
  function pos(cx, cy) {
    var r = mj.getBoundingClientRect();
    if (!r.width || !r.height) { return null; }
    var x = (cx - r.left) / r.width, y = (cy - r.top) / r.height;
    return { x: Math.max(0, Math.min(1, x)), y: Math.max(0, Math.min(1, y)), cx: cx, cy: cy, inside: x >= 0 && x <= 1 && y >= 0 && y <= 1 };
  }
  function f4(v) { return v.toFixed(4); }
  function sendTouch(kind, p) { if (p) { send('t ' + kind + ' ' + f4(p.x) + ' ' + f4(p.y)); } }
  function findT(list, id) { for (var i = 0; i < list.length; i++) { if (list[i].identifier === id) { return list[i]; } } return null; }
  // Old WebKit may give both fingers the same identifier: then go by list order.
  function two(list) {
    if (list.length >= 2 && list[0].identifier === list[1].identifier) { return [list[0], list[1]]; }
    var a = findT(list, fingers[0]), b = findT(list, fingers[1]);
    return a && b ? [a, b] : null;
  }
  // Last known position of each finger: if a move event lists only the finger that moved (old WebKit may), the
  // other one keeps its place and the pinch still goes out.
  var fpos = [null, null];
  function remember(list) {
    var ab = two(list);
    if (ab) { fpos[0] = pos(ab[0].clientX, ab[0].clientY) || fpos[0]; fpos[1] = pos(ab[1].clientX, ab[1].clientY) || fpos[1]; return 2; }
    var n = 0;
    for (var i = 0; i < list.length; i++) {
      var k = list[i].identifier === fingers[0] ? 0 : list[i].identifier === fingers[1] ? 1 : -1;
      if (k >= 0) { fpos[k] = pos(list[i].clientX, list[i].clientY) || fpos[k]; n++; }
    }
    return n;
  }
  function sendPos(kind, idx) {
    var p0 = fpos[0], p1 = fpos[1];
    if (!p0 || !p1) { return false; }
    return send('mt ' + kind + ' ' + idx + ' ' + f4(p0.x) + ' ' + f4(p0.y) + ' ' + f4(p1.x) + ' ' + f4(p1.y));
  }
  var span0 = 0;
  function span() { var a = fpos[0], b = fpos[1]; return a && b ? Math.round(Math.sqrt((a.cx - b.cx) * (a.cx - b.cx) + (a.cy - b.cy) * (a.cy - b.cy))) : 0; }
  function sendPair(kind, idx, list) { remember(list); return sendPos(kind, idx); }
  function secondFinger(list) {
    var o = null;
    for (var i = 0; i < list.length; i++) { if (list[i].identifier !== fingers[0]) { o = list[i]; break; } }
    if (!o && list.length >= 2) { o = list[1]; }
    if (!o) { return; }
    fingers[1] = o.identifier;
    fpos = [fpos[0], null];
    var ok = sendPair('pd', 1, list); span0 = span();
    pairMoves = 0; pairEvents = 0; allMoves = 0; minT = 9; maxT = 0;
    // Pinch diagnostics into the report (first gestures of a page): ids the browser gives, sent or not.
    if (pinchLogged < 6) { pinchLogged++; lg('pinch start: ' + (ok ? 'sent' : 'NOT sent') + ' · ids ' + fingers[0] + ',' + fingers[1] + ' · touches ' + list.length); }
  }
  var dots = [], dotN = 0;
  function dot(p) {
    var d = dots[dotN % 3];
    if (!d) { d = dots[dotN % 3] = document.createElement('div'); d.className = 'dot'; document.body.appendChild(d); }
    dotN++;
    d.style.left = p.cx + 'px'; d.style.top = p.cy + 'px'; d.style.display = 'block';
    if (d.hideT) { clearTimeout(d.hideT); }
    d.hideT = setTimeout(function () { d.style.display = 'none'; d.hideT = null; }, 350);
  }
  wrap.addEventListener('touchstart', function (e) {
    e.preventDefault(); lastTouchT = now();
    if (touching && fingers.length === 1 && e.touches.length >= 2) { secondFinger(e.touches); return; }
    if (touching) { return; }
    gestures++;
    if (gestures <= 3) { lg('gesture ' + gestures + ': touches at start ' + e.touches.length); }
    var t = e.changedTouches[0], p = pos(t.clientX, t.clientY);
    if (!p || !p.inside) { return; }
    fingers = [t.identifier]; touching = true; fpos = [p, null];
    sendTouch('d', p); dot(p);
    if (e.touches.length >= 2) { secondFinger(e.touches); }
  }, active(false));
  // Moves and ends are taken on the whole document (only while a gesture started on the picture): MCU1 gave the
  // picture two fingers down but no moves at all (report 13.12: «move events 0»).
  document.addEventListener('touchmove', function (e) {
    if (!touching) { return; }
    e.preventDefault(); lastTouchT = now();
    if (fingers.length === 1 && e.touches.length >= 2) { secondFinger(e.touches); lastMove = now(); return; }
    if (fingers.length === 2) {
      // Every move event updates the fingers' positions (touches and changedTouches), even between samples.
      allMoves++; if (e.touches.length < minT) { minT = e.touches.length; } if (e.touches.length > maxT) { maxT = e.touches.length; }
      remember(e.touches); remember(e.changedTouches);
    }
    var n = now(); if (n - lastMove < moveGap) { return; }
    lastMove = n;
    if (fingers.length === 2) {
      pairEvents++; lastPairTouches = e.touches.length;
      if (sendPos('m', 0)) { pairMoves++; } return;
    }
    var t = findT(e.touches, fingers[0]) || e.changedTouches[0], pm = pos(t.clientX, t.clientY);
    if (pm) { fpos[0] = pm; }
    sendTouch('m', pm);
  }, active(false));
  function touchEnd(e) {
    if (!touching) { return; }
    e.preventDefault(); lastTouchT = now();
    if (fingers.length === 2) {          // one of two fingers up: the other goes on alone
      var same = fingers[0] === fingers[1];
      var up = same ? (e.touches.length ? 1 : 0) : findT(e.changedTouches, fingers[0]) ? 0 : findT(e.changedTouches, fingers[1]) ? 1 : -1;
      if (up < 0) { return; }
      var all = [], i;
      for (i = 0; i < e.touches.length; i++) { all.push(e.touches[i]); }
      for (i = 0; i < e.changedTouches.length; i++) { all.push(e.changedTouches[i]); }
      if (same && all.length >= 2 && up === 0) { all = [all[1], all[0]]; }
      sendPair('pu', up, all);
      if (pinchLogged <= 6) { lg('pinch end: move events ' + allMoves + ' (touches ' + minT + '..' + maxT + ') · sampled ' + pairEvents + ' · moves sent ' + pairMoves + ' · finger ' + up + ' up · span ' + span0 + '→' + span() + ' px'); }
      fingers = [fingers[1 - up]];
      if (e.touches.length) { return; }
    }
    touching = false;
    var t = findT(e.changedTouches, fingers[0]) || e.changedTouches[0];
    fingers = [];
    sendTouch('u', pos(t.clientX, t.clientY));
  }
  document.addEventListener('touchend', touchEnd, false);
  document.addEventListener('touchcancel', touchEnd, false);
  // Mouse, for testing on a computer (ignored right after a touch: emulated mouse events).
  var mouseDown = false;
  mj.setAttribute('draggable', 'false');
  mj.addEventListener('dragstart', function (e) { e.preventDefault(); }, false);    // an image drag swallowed mouseup
  wrap.addEventListener('mousedown', function (e) {
    e.preventDefault();
    if (now() - lastTouchT < 800) { return; }
    var p = pos(e.clientX, e.clientY); if (!p || !p.inside) { return; }
    mouseDown = true; sendTouch('d', p); dot(p);
  }, false);
  wrap.addEventListener('mousemove', function (e) {
    if (!mouseDown) { return; }
    var n = now(); if (n - lastMove > 30) { lastMove = n; sendTouch('m', pos(e.clientX, e.clientY)); }
  }, false);
  window.addEventListener('mouseup', function (e) { if (mouseDown) { mouseDown = false; sendTouch('u', pos(e.clientX, e.clientY)); } }, false);

  // ---------- dock ----------
  var panel = { fav: [], rec: [], bat: -1, net: '' }, panelText = '', shapeInfo = { s: 'fixed', v: false };
  var MAPS = { 'com.waze': 1, 'com.google.android.apps.maps': 1, 'com.iternio.abrpapp': 1, 'cz.seznam.mapy': 1, 'com.here.app.maps': 1, 'net.osmand': 1, 'net.osmand.plus': 1 };
  var pendingJson = {}, appsFailed = false;
  function requestJson(path, done) {
    if (pendingJson[path]) {
      if (path === '/panel') { pendingJson[path].again = true; }
      return;
    }
    var x, timer, token = pendingJson[path] = {};
    function finish(data, raw) {
      if (pendingJson[path] !== token) { return; }
      delete pendingJson[path];
      clearTimeout(timer);
      if (!raw && x) { try { x.abort(); } catch (ignore) {} }
      if (token.again) { requestJson(path, done); }
      done(data, raw);
    }
    function fail() { finish(null, ''); }
    try {
      x = new XMLHttpRequest();
      x.open('GET', base() + path + '?t=' + new Date().getTime(), true);
      x.onload = function () {
        var data, raw;
        try {
          if (x.status !== 200) { return fail(); }
          raw = x.responseText;
          data = JSON.parse(raw);
        } catch (e) { return fail(); }
        finish(data, raw);
      };
      x.onerror = x.onabort = x.ontimeout = fail;
      timer = setTimeout(fail, 8000);
      x.send();
    } catch (e) { fail(); }
  }
  function loadPanel() {
    requestJson('/panel', function (data, raw) {
      if (!data || !Array.isArray(data.fav) || !Array.isArray(data.rec) || raw === panelText) { return; }
      panel = data; panelText = raw; drawDock();
    });
  }
  function appBtn(a, cls) {
    return '<button class="' + cls + '" data-c="' + esc(a.c) + '"><img src="' + base() + '/icon/' + esc(a.c) + '" alt="">' + (cls === 'tile' ? esc(a.n) : '') + '</button>';
  }
  function drawDock() {
    var d = new Date(), m = d.getMinutes(), bat = panel.bat >= 0 ? panel.bat + '%' + (panel.chg ? '+' : '') : '';
    var h = '<div class="st"><div class="tm">' + d.getHours() + ':' + (m < 10 ? '0' : '') + m + '</div><div class="bt">' + esc(bat) + '</div></div><div class="apps">';
    var seen = {}, list = panel.fav.concat(panel.rec), i;
    for (i = 0; i < list.length; i++) { if (!seen[list[i].c]) { seen[list[i].c] = 1; h += appBtn(list[i], 'app'); } }
    h += '</div>';
    // Maps on top: zoom buttons (MCU1's browser does not pass two moving fingers to the page).
    if (MAPS[top]) { h += '<button data-k="zin">＋</button><button data-k="zout">－</button>'; }
    // Video app on top (MCU1 shape by app): 16:9 ↔ back.
    if (shapeInfo.v) { h += '<button data-k="wide">' + (shapeInfo.s === 'wide' ? '▯' : '16:9') + '</button>'; }
    h += '<button data-k="back">◀</button><button data-k="home">●</button><button data-k="recents">■</button><button data-k="set">⚙</button>';
    dock.innerHTML = h;
  }
  setInterval(function () { if (ws && ws.readyState === 1) { loadPanel(); } }, 30000);
  onTapIn(dock, function (el) {
    var c = el.getAttribute('data-c'), k = el.getAttribute('data-k');
    if (c) { launch(c, el); return; }
    // MCU1 can deliver one tap twice within ~20 ms (report 13.12: «dock home» ×2): a toggle opened and closed the
    // menu at once. So ● ■ ⚙ only OPEN their sheet (✕ or ◀ closes), and the same key within 600 ms is ignored.
    var t = new Date().getTime();
    if (k === lastKey && t - lastKeyAt < ((k === 'zin' || k === 'zout') ? 350 : 600)) { return; }
    lastKey = k; lastKeyAt = t;
    if (k === 'back') { if (anySheet()) { closeSheets(); } else { send('k back'); } }
    // MCU1: the app list is the car home ON the car screen, drawn by the phone (as in 1.x): no page of icons here.
    else if (k === 'home') { if (set.menu === 'android') { closeSheets(); send('home all ' + set.hsize); } else if ($('menu').style.display !== 'block') { openMenu(false); } }
    else if (k === 'recents') { if (set.menu === 'android') { closeSheets(); send('home recents ' + set.hsize); } else if ($('recents').style.display !== 'block') { openRecents(); } }
    else if (k === 'set') { if ($('settings').style.display !== 'block') { openSettings(); } }
    else if (k === 'wide') { send('wide'); }
    else if (k === 'zin') { send('zoom in'); }
    else if (k === 'zout') { send('zoom out'); }
    if (!send('lg dock ' + k)) { showMsg('Немає зв’язку з телефоном · Phone disconnected'); }
  });
  // One launch per 1.5 s: a slow car screen made people tap again and again (report 13.12: YouTube 10× in 6 s).
  var lastLaunch = '', lastLaunchAt = -10000;
  var lastKey = '', lastKeyAt = 0;
  function launch(c, el) {
    var n = new Date().getTime();
    if (n - lastLaunchAt < 1500) { return; }
    lastLaunch = c; lastLaunchAt = n;
    if (el) { el.style.opacity = '0.4'; }
    closeSheets(); send('launch ' + c);
    showNote('Відкриваю… · Opening…');
  }

  // ---------- sheets: app menu, recents, settings ----------
  var menuAuto = false, allApps = null;
  function anySheet() { return $('menu').style.display === 'block' || $('recents').style.display === 'block' || $('settings').style.display === 'block'; }
  function closeSheets() {
    resetIcons();
    $('menu').style.display = 'none'; $('recents').style.display = 'none'; $('settings').style.display = 'none';
    menuAuto = false;
    try { $('q').blur(); } catch (e) {}
  }
  function openMenu(auto) {
    closeSheets(); menuAuto = auto;
    $('menu').style.display = 'block'; $('q').value = ''; shownCount = PAGE;
    if (!allApps) {
      appsFailed = false;
      requestJson('/apps', function (data) {
        appsFailed = !Array.isArray(data);
        if (!appsFailed) { allApps = data; }
        if ($('menu').style.display === 'block') { drawMenu(); }
      });
    }
    drawMenu();
  }
  // App menu with icons, but few at a time (report 13.12: 120 icons requested at once froze MCU1): a page of
  // PAGE tiles, «More» adds the next page, and icons load one or two at a time in order.
  var PAGE = mcu1 ? 18 : 36, shownCount = PAGE, iconQueue = [], iconJobs = [], ICON_PARALLEL = mcu1 ? 1 : 3;
  function lazyBtn(a) {
    return '<button class="tile" data-c="' + esc(a.c) + '"><img data-src="' + base() + '/icon/' + esc(a.c) + '" alt="">' + esc(a.n) + '</button>';
  }
  function resetIcons() {
    iconQueue = [];
    while (iconJobs.length) { iconJobs[0](true); }
  }
  function startIcon(img) {
    var timer;
    function finish(cancel) {
      var i = iconJobs.indexOf(finish);
      if (i < 0) { return; }
      iconJobs.splice(i, 1);
      clearTimeout(timer);
      img.onload = img.onerror = null;
      if (cancel) { img.removeAttribute('src'); }
      pumpIcons();
    }
    iconJobs.push(finish);
    img.onload = img.onerror = function () { finish(false); };
    timer = setTimeout(function () { finish(true); }, 8000);
    try { img.src = img.getAttribute('data-src'); } catch (e) { finish(true); }
  }
  function pumpIcons() {
    while (iconJobs.length < ICON_PARALLEL && iconQueue.length) {
      var img = iconQueue.shift();
      if (img.parentNode && $('menu').style.display === 'block') { startIcon(img); }
    }
  }
  function drawMenu() {
    var q = $('q').value.toLowerCase().replace(/^\s+|\s+$/g, ''), h = '', i, n = 0, more = false;
    if (!q && panel.fav.length) {
      h += '<div class="sep">Улюблені · Favourites</div>';
      for (i = 0; i < panel.fav.length; i++) { h += lazyBtn(panel.fav[i]); }
      h += '<div class="sep">Усі · All</div>';
    }
    var list = allApps || [];
    for (i = 0; i < list.length; i++) {
      if (q && list[i].n.toLowerCase().indexOf(q) < 0) { continue; }
      if (n >= shownCount) { more = true; break; }
      h += lazyBtn(list[i]); n++;
    }
    if (more) { h += '<button class="tile name" data-more="1">Ще · More ▾</button>'; }
    if (!allApps) { h += '<div class="hint">' + (appsFailed ? 'Відкрийте меню ще раз · Reopen menu' : '…') + '</div>'; }
    else if (!n) { h += '<div class="hint">Нічого не знайдено · Nothing found</div>'; }
    resetIcons();
    $('grid').innerHTML = h;
    var imgs = $('grid').getElementsByTagName('img');
    for (i = 0; i < imgs.length; i++) { iconQueue.push(imgs[i]); }
    pumpIcons();
  }

  $('q').addEventListener('input', drawMenu, false);
  $('q').addEventListener('keyup', drawMenu, false);
  onTap($('q'), function () { try { $('q').focus(); } catch (e) {} });
  onTapIn($('grid'), function (el) {
    if (el.getAttribute('data-more')) { shownCount += PAGE; drawMenu(); return; }
    if (el.getAttribute('data-c')) { launch(el.getAttribute('data-c'), el); }
  });
  onTap($('menuClose'), closeSheets);

  function openRecents() {
    closeSheets(); $('recents').style.display = 'block';
    var h = '', i;
    for (i = 0; i < panel.rec.length; i++) { h += appBtn(panel.rec[i], 'tile'); }
    $('recGrid').innerHTML = h || '<div class="hint">Ще нічого не відкривали · Nothing opened yet</div>';
  }
  onTapIn($('recGrid'), function (el) { if (el.getAttribute('data-c')) { launch(el.getAttribute('data-c'), el); } });
  onTap($('recClose'), closeSheets);

  // Settings: option buttons SELECT a value (a duplicated tap changes nothing).
  function options(boxId, list, current, label, pick) {
    var h = '', i;
    for (i = 0; i < list.length; i++) { h += '<button data-v="' + list[i] + '"' + (list[i] === current ? ' class="on"' : '') + '>' + label(list[i]) + '</button>'; }
    $(boxId).innerHTML = h;
    $(boxId).pick = pick;
  }
  function wireOptions(boxId) { onTapIn($(boxId), function (el) { $(boxId).pick(el.getAttribute('data-v')); }); }
  var SIZE = { xs: 'Мінімальний · Minimal', s: 'Легкий · Light', m: 'Середній · Medium', f: 'Повний · Full' };
  var sizesShown = '';
  function buildSizes(list, cur) {
    var key = list.join(',') + '/' + cur;
    if (key === sizesShown) { return; }
    sizesShown = key;
    options('optSize', list, cur, function (v) { return SIZE[v] || v; }, function (v) { set.size = v; store('size', v); sizesShown = ''; areaSoon(); });
    $('sizeHint').innerHTML = esc('→ ' + (state.w || 0) + '×' + (state.h || 0) + (mcu1 ? ' · MCU1: Легкий — найкращий баланс · Light is the best balance' : ''));
  }
  function buildSettings() {
    options('optScale', ['s', 'm', 'l'], set.scale, function (v) { return v.toUpperCase(); }, function (v) { set.scale = v; store('scale', v); buildSettings(); areaSoon(); });
    $('optFit').parentNode.style.display = mcu1 ? 'none' : 'block';     // MCU1: no choice, always 1:1 (as in 1.x)
    options('optFit', ['1', '0'], set.fit, function (v) { return v === '1' ? 'Заповнити · Fill' : '1:1'; }, function (v) { set.fit = v; store('fit', v); buildSettings(); place(); areaSoon(); });
    $('optShape').parentNode.style.display = mcu1 ? 'block' : 'none';
    options('optShape', ['1', '0'], set.shape, function (v) { return v === '1' ? 'Під додаток · By app' : 'Фіксована · Fixed'; },
      function (v) { set.shape = v; store('shape', v); buildSettings(); areaSoon(); });
    options('optMenu', ['android', 'page'], set.menu, function (v) { return v === 'android' ? 'Екран Android · Android screen' : 'Список іконок · Icon list'; },
      function (v) { set.menu = v; store('menu', v); buildSettings(); send('menu ' + set.menu + ' ' + set.hsize); });
    $('optHsize').parentNode.style.display = set.menu === 'android' ? 'block' : 'none';
    options('optHsize', ['l', 'm', 's'], set.hsize, function (v) { return { l: 'Великі · Large (MCU1)', m: 'Середні · Medium', s: 'Компактні · Compact (MCU2)' }[v]; },
      function (v) { set.hsize = v; store('hsize', v); buildSettings(); send('menu ' + set.menu + ' ' + set.hsize); });
    options('optStat', ['1', '0'], set.stat, function (v) { return v === '1' ? 'Показувати · Show' : 'Сховати · Hide'; },
      function (v) { set.stat = v; store('stat', v); buildSettings(); showStats(); });
    options('optDock', ['auto', 'bottom', 'left', 'right'], set.dock, function (v) { return { auto: 'Авто', bottom: 'Знизу · Bottom', left: 'Зліва · Left', right: 'Справа · Right' }[v]; },
      function (v) { set.dock = v; store('dock', v); buildSettings(); layout(); });
  }
  wireOptions('optSize'); wireOptions('optScale'); wireOptions('optFit'); wireOptions('optDock'); wireOptions('optShape'); wireOptions('optStat'); wireOptions('optMenu'); wireOptions('optHsize');
  function openSettings() { closeSheets(); buildSettings(); sizesShown = ''; showStats(); $('settings').style.display = 'block'; }
  onTap($('setClose'), closeSheets);
  onTap($('bReport'), function () { lg('⚠ report requested from the car'); send('report'); }, 3000);
  onTap($('bReload'), function () { lg('reload pressed (page button)'); setTimeout(function () { location.reload(); }, 150); }, 1000);

  // ---------- start ----------
  // Clock: only its text changes (a full dock redraw reloads the icons).
  setInterval(function () {
    var t = dock.querySelector ? dock.querySelector('.tm') : null, d = new Date(), m = d.getMinutes();
    if (t) { t.innerHTML = d.getHours() + ':' + (m < 10 ? '0' : '') + m; }
  }, 30000);
  drawDock();
  layout();
  connect();
})();
