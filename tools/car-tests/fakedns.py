"""A DNS server for the car tests: answers *.sslip.io names like sslip.io (a.b.c.d.sslip.io → a.b.c.d) while
/tmp/fakedns.mode says 'ok'; with 'hang' it reads queries and never answers (a car whose name lookups go nowhere)."""
import socket, struct, re
s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM); s.bind(('127.0.0.1', 53))
def mode():
    try: return open('/tmp/fakedns.mode').read().strip()
    except Exception: return 'ok'
while True:
    q, a = s.recvfrom(512)
    if mode() != 'ok': continue
    tid, flags, qd = struct.unpack('>HHH', q[:6]); i = 12; labels = []
    while q[i]: labels.append(q[i+1:i+1+q[i]].decode()); i += 1 + q[i]
    qtype = struct.unpack('>H', q[i+1:i+3])[0]; qend = i + 5; name = '.'.join(labels)
    m = re.match(r'^(\d+)\.(\d+)\.(\d+)\.(\d+)\.sslip\.io$', name)
    if m and qtype == 1:
        ans = b'\xc0\x0c' + struct.pack('>HHIH', 1, 1, 60, 4) + bytes(int(x) for x in m.groups())
        s.sendto(struct.pack('>HHHHHH', tid, 0x8180, 1, 1, 0, 0) + q[12:qend] + ans, a)
    else:
        s.sendto(struct.pack('>HHHHHH', tid, 0x8180 if m else 0x8183, 1, 0, 0, 0) + q[12:qend], a)
