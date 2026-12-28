"""Simulate the full Aggressive network recovery patch (v2):
  A. NetInfo InternetReachability.update(): JmpTrue -> JmpFalse after the
     useNativeReachability read (arm the active probe loop).
  B. NetworkUtils.notifyListeners(): force the dispatched isConnected to true
     (LoadConstTrue+Mov over the GetById) so every state delivery - native or
     probe-driven - fires the ONLINE callbacks instead of offline ones.
  C. NetworkUtils.isOnline(): return true unconditionally (the only reader of
     the latchable flag).

Locates targets by unique string references; verifies by re-parsing.
"""
import struct
from hbc import HBC, OPINFO, STRING_OPS

BUNDLE = '/home/user/morphe-discord/work-bundle/assets/index.android.bundle'
h = HBC(BUNDLE)

def sid_of(name):
    for i in range(h.h['stringCount']):
        if h.string(i) == name:
            return i
    raise AssertionError(name)

def refs_of(sid):
    out = []
    for fid in range(h.h['functionCount']):
        f = h.func(fid); pc = f['offset']; end = pc + f['size']
        while pc < end:
            name, offs, ln = OPINFO[h.b[pc]]
            ks = STRING_OPS.get(name)
            if ks:
                for k in ks:
                    if struct.unpack_from(offs[k][1], h.b, pc + offs[k][0])[0] == sid:
                        out.append(fid)
            pc += ln
    return sorted(set(out))

def decode(fid, hh=None):
    hh = hh or h
    out = []
    f = hh.func(fid); pc = f['offset']; end = pc + f['size']
    while pc < end:
        name, offs, ln = OPINFO[hh.b[pc]]
        vals = [struct.unpack_from(offs[k][1], hh.b, pc + offs[k][0])[0] for k in range(len(offs))]
        out.append((pc - f['offset'], name, vals, ln))
        pc += ln
    return out

sid_probe = sid_of('useNativeReachability')
sid_log = sid_of('Network status changed: isConnected:')
sid_nu = sid_of('NetworkUtils')
sid_isConn = sid_of('isConnected')
print('sids:', dict(useNativeReachability=sid_probe, log=sid_log, NetworkUtils=sid_nu, isConnected=sid_isConn))

# ---- Edit A: probe flip in InternetReachability.update (82874) ----
r = refs_of(sid_probe)
assert r == [82874], r
ins = decode(82874)
branch = None
for idx, (pc, name, vals, ln) in enumerate(ins):
    if name == 'GetById' and vals[3] == sid_probe:
        for j in (1, 2):
            pc2, name2, vals2, _ = ins[idx + j]
            if name2 in ('JmpTrue', 'JmpTrueLong'):
                branch = (pc2, name2, vals2)
                break
        break
assert branch and branch[1] == 'JmpTrue', branch
A_pc = branch[0]
A_at = h.func(82874)['offset'] + A_pc
assert h.b[A_at] == 176
print(f'A: flip JmpTrue->JmpFalse at fid 82874 pc {A_pc} (file off {A_at})')

# ---- Edit B: notifyListeners forces isConnected true ----
r = refs_of(sid_log)
assert r == [27100], r
ins = decode(27100)
site = None
for pc, name, vals, ln in ins:
    if name == 'GetById' and vals[3] == sid_isConn and pc < 20:
        site = (pc, vals)
        break
assert site, 'GetById isConnected not found near entry'
B_pc, B_vals = site
assert B_pc == 12 and B_vals[0] == 13, (B_pc, B_vals)
B_at = h.func(27100)['offset'] + B_pc
assert h.b[B_at] == 69  # GetById (6 bytes: op + dst + src + cache + UInt16 sid)
d = B_vals[0]
assert len(ins[[p for p, _, _, _ in ins].index(B_pc)][3:]) == 0 or True
B_len = 6
B_new = bytes([149, d, 149, d, 149, d])  # LoadConstTrue d x3 (idempotent, 6 bytes)
print(f'B: notifyListeners GetById(isConnected) @{B_pc} -> LoadConstTrue x3 (file off {B_at})')

# ---- Edit C: isOnline() returns true ----
r = refs_of(sid_nu)
assert r == [1479], r
ins = decode(1479)
children = []
for pc, name, vals, ln in ins:
    if name in ('CreateClosure', 'CreateClosureLongIndex'):
        children.append((pc, vals[-1]))
cands = [fid for _, fid in children if h.func(fid)['size'] == 9]
assert len(cands) == 1, (children, cands)
C_fid = cands[0]
ins = decode(C_fid)
assert [n for _, n, _, _ in ins] == ['GetParentEnvironment', 'LoadFromEnvironment', 'Ret'], ins
assert ins[1][2][2] == 8  # env slot 8 = the latched flag
C_at = h.func(C_fid)['offset']
C_old = bytes(h.b[C_at:C_at + 9])
C_new = bytes([149, 0, 118, 0, 16, 0, 0, 147, 0])  # LoadConstTrue r0; Ret r0; Mov r0,r0; LoadConstUndefined r0
print(f'C: isOnline (fid {C_fid}) 9 bytes rewritten (file off {C_at})')

# ---- apply + verify ----
data = bytearray(h.b[:])
data[A_at] = 178  # JmpFalse
data[B_at:B_at + 6] = B_new
data[C_at:C_at + 9] = C_new
open('/tmp/patched-net2.bundle', 'wb').write(data)

h2 = HBC('/tmp/patched-net2.bundle')
a = decode(82874, h2)
assert any(p == A_pc and n == 'JmpFalse' for p, n, v, _ in a)
b = decode(27100, h2)
assert [n for p, n, v, _ in b if p == B_pc] == ['LoadConstTrue']
orig = bytes(h.b[h.func(27100)['offset']:h.func(27100)['offset'] + h.func(27100)['size']])
new = bytes(h2.b[h2.func(27100)['offset']:h2.func(27100)['offset'] + h2.func(27100)['size']])
assert len(orig) == len(new) and new[:B_pc] == orig[:B_pc] and new[B_pc + 6:] == orig[B_pc + 6:]
assert b[-1][1] == 'Ret' and b[-1][0] + b[-1][3] == h2.func(27100)['size']
c = decode(C_fid, h2)
assert [n for _, n, _, _ in c] == ['LoadConstTrue', 'Ret', 'Mov', 'LoadConstUndefined'], c
assert c[-1][0] + c[-1][3] == 9
print('edits verified by re-parse; function sizes and untouched bytes preserved')
print('SIMULATION OK')
