"""Drive the MCU1 emulator: python3 drive.py; import Emu."""
import subprocess, threading, time, queue, os
class Emu:
    def __init__(self):
        import shutil
        if not os.environ.get('TD_KEEP_CACHE'): shutil.rmtree('/tmp/emu1-appcache', ignore_errors=True)   # each run starts with no kept page
        env = dict(os.environ, QT_QPA_PLATFORM='offscreen')
        self.p = subprocess.Popen([os.path.join(os.path.dirname(os.path.abspath(__file__)), 'emu1')], stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, env=env, bufsize=1)
        self.q = queue.Queue(); self.lines = []
        threading.Thread(target=self._rd, daemon=True).start()
    def _rd(self):
        for l in self.p.stdout:
            l = l.rstrip('\n'); self.lines.append(l)
            if l.startswith(('EVAL', 'SHOT', 'TOUCH', 'LOADED')): self.q.put(l)
    def cmd(self, c, wait=True):
        while not self.q.empty(): self.q.get_nowait()      # drop late answers of calls that timed out
        self.p.stdin.write(c + '\n'); self.p.stdin.flush()
        return self.q.get(timeout=20) if wait else None
    def js(self, code): return self.cmd('eval ' + code.replace('\n', ' '))[5:]
    def open(self, url):
        self.p.stdin.write('open ' + url + '\n'); self.p.stdin.flush()
        while True:
            l = self.q.get(timeout=30)
            if l.startswith('LOADED'): return l
    def touch(self, kind, *pts): return self.cmd('touch %s %s' % (kind, ' '.join('%d:%d:%d:%s' % p for p in pts)))
    def console(self): return [l for l in self.lines if l.startswith(('CONSOLE', 'ALERT')) and 'WebSocket network error' not in l and 'closed before the connection is established' not in l]
    def close(self):
        try: self.cmd('quit', False); self.p.wait(5)
        except Exception: self.p.kill()
