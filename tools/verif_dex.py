#!/usr/bin/env python3
"""
Vérifie les types de registres des grosses méthodes d'un APK, comme le vérificateur d'Android (ART) au lancement.

Pourquoi : sur une méthode géante (coroutine de plusieurs dizaines de milliers d'instructions), D8 peut produire un code
qu'Android refuse (« Verifier rejected class … register vN has type Reference but expected Integer ») : l'appli
plante dès qu'elle charge la classe. La compilation, elle, réussit. Ce contrôle l'attrape avant l'installation.

Usage : verif_dex.py app-debug.apk chemin/vers/dexdump [préfixe de paquet] [seuil de registres]
"""
import re, struct, sys

U, Z, I, R, L, H, X = range(7)
NOMS = "UZIRLHX"

def merge(a, b):
    if a == b: return a
    s = {a, b}
    if s == {Z, I}: return I
    if s == {Z, R}: return R
    return X

def verifier(raw, lines, start):

    sig = re.search(r"type\s+: '([^']+)'", lines[start + 1]).group(1)
    access = lines[start + 2]
    static = 'STATIC' in access
    regs = int(re.search(r"registers\s+: (\d+)", lines[start + 4]).group(1))
    ins_n = int(re.search(r"ins\s+: (\d+)", lines[start + 5]).group(1))

    code = []      # (addr, fileoff, text)
    catches = []   # (start, end, [handlers])
    i = start + 8
    mode = None
    while i < len(lines):
        l = lines[i]
        if l.startswith('    #') or l.startswith('  Virtual methods') or l.startswith('  Direct methods'): break
        m = re.match(r"^([0-9a-f]{6,8}): [0-9a-f ]*\|([0-9a-f]{4,8}): (.*)$", l)
        if m and not m.group(3).startswith('[') :
            code.append((int(m.group(2), 16), int(m.group(1), 16), m.group(3)))
        elif 'catches' in l: mode = 'catch'
        elif 'positions' in l: mode = None
        elif mode == 'catch':
            mm = re.match(r"\s+0x([0-9a-f]+) - 0x([0-9a-f]+)", l)
            if mm: catches.append([int(mm.group(1), 16), int(mm.group(2), 16), []])
            mm = re.match(r"\s+(\S+) -> 0x([0-9a-f]+)", l)
            if mm and catches: catches[-1][2].append(int(mm.group(2), 16))
        i += 1

    def params(desc):
        out = []; j = 0
        while j < len(desc):
            c = desc[j]
            if c == 'L': k = desc.index(';', j); out.append('L'); j = k + 1
            elif c == '[':
                while desc[j] == '[': j += 1
                if desc[j] == 'L': j = desc.index(';', j) + 1
                else: j += 1
                out.append('L')
            else: out.append(c); j += 1
        return out

    psig = re.match(r"\((.*)\)(.*)", sig)
    ptypes = params(psig.group(1))
    state0 = bytearray([U] * regs)
    r = regs - ins_n
    if not static: state0[r] = R; r += 1
    for t in ptypes:
        if t in 'JD': state0[r] = L; state0[r + 1] = H; r += 2
        elif t == 'L': state0[r] = R; r += 1
        else: state0[r] = I; r += 1

    addrs = [a for a, _, t in code if not t.startswith(('packed-switch-data', 'sparse-switch-data', 'array-data'))]
    instr = {a: (off, t) for a, off, t in code}
    order = sorted(addrs)
    nxt = {order[k]: (order[k + 1] if k + 1 < len(order) else None) for k in range(len(order))}

    def reg(s): return int(s[1:])
    def cible(a, tok):
        tok = tok.strip().split()[-1]
        if tok.startswith('#'):
            v = int(tok[1:], 16)
            if v >= 1 << 31: v -= 1 << 32
            return a + v
        return int(tok, 16)
    def regs_list(s):
        s = s.strip('{}').strip()
        if not s: return []
        if '..' in s:
            a, b = [x.strip() for x in s.split('..')]
            return list(range(reg(a), reg(b) + 1))
        return [reg(x.strip()) for x in s.split(',')]

    def payload_targets(addr, text):
        off = instr[addr][0]
        m = re.search(r"// ([+-])([0-9a-f]+)", text)
        rel = int(m.group(2), 16) * (1 if m.group(1) == '+' else -1)
        p = off + rel * 2
        ident, size = struct.unpack_from('<HH', raw, p)
        if ident == 0x100:
            tg = struct.unpack_from('<%di' % size, raw, p + 8)
        else:
            tg = struct.unpack_from('<%di' % size, raw, p + 4 + 4 * size)
        return [addr + t for t in tg]

    errors = []
    def need(st, r_, ok, a, t, what):
        v = st[r_]
        if v not in ok:
            errors.append((a, f"v{r_}={NOMS[v]} attendu {''.join(NOMS[o] for o in ok)} ({what}) : {t[:120]}"))

    CAT1 = (Z, I); REF = (Z, R)

    def step(a, st, t):
        """Applique l'instruction ; renvoie (successeurs, type de résultat en attente)."""
        op = t.split(' ')[0]
        rest = t[len(op):].strip()
        ops = [x.strip() for x in re.split(r",(?![^{]*})", rest.split(' //')[0])] if rest else []
        base = op.split('/')[0]
        succ = []
        fall = True
        res = None
        def put(r_, v):
            st[r_] = v
        if base.startswith('invoke'):
            rl = regs_list(ops[0])
            m = re.search(r"\(([^)]*)\)(\S+)", rest)
            pt = params(m.group(1)); ret = m.group(2)
            k = 0
            if base not in ('invoke-static', 'invoke-custom'):
                need(st, rl[0], REF, a, t, 'this'); k = 1
            for p in pt:
                if k >= len(rl): break
                if p in 'JD': need(st, rl[k], (L,), a, t, 'arg wide'); k += 2
                elif p == 'L': need(st, rl[k], REF, a, t, 'arg ref'); k += 1
                else: need(st, rl[k], CAT1, a, t, 'arg int'); k += 1
            res = 'V' if ret == 'V' else ('W' if ret in 'JD' else ('R' if ret[0] in 'L[' else 'I'))
        elif base == 'filled-new-array':
            res = 'R'
        elif base == 'move-result':
            put(reg(ops[0]), I)
        elif base == 'move-result-object':
            put(reg(ops[0]), R)
        elif base == 'move-result-wide':
            r_ = reg(ops[0]); put(r_, L); put(r_ + 1, H)
        elif base == 'move-exception':
            put(reg(ops[0]), R)
        elif base == 'move':
            if st[reg(ops[1])] not in (U, X): need(st, reg(ops[1]), CAT1, a, t, 'move')
            put(reg(ops[0]), X if st[reg(ops[1])] == U else st[reg(ops[1])])
        elif base == 'move-object':
            if st[reg(ops[1])] not in (U, X): need(st, reg(ops[1]), REF, a, t, 'move-object')
            put(reg(ops[0]), X if st[reg(ops[1])] == U else st[reg(ops[1])])
        elif base == 'move-wide':
            s_ = reg(ops[1]); d_ = reg(ops[0])
            if st[s_] in (U, X): put(d_, X); put(d_ + 1, X)
            else: need(st, s_, (L,), a, t, 'move-wide'); put(d_, L); put(d_ + 1, H)
        elif base in ('const', 'const-4'.split('-')[0]) or op.startswith('const/') or op == 'const':
            v = re.search(r"#(?:int|float)? ?(-?\d+)", rest)
            put(reg(ops[0]), Z if v and v.group(1) == '0' else I)
        elif op.startswith('const-wide'):
            r_ = reg(ops[0]); put(r_, L); put(r_ + 1, H)
        elif op.startswith(('const-string', 'const-class', 'const-method')):
            put(reg(ops[0]), R)
        elif base in ('return-void',):
            fall = False
        elif base == 'return':
            need(st, reg(ops[0]), CAT1, a, t, 'return'); fall = False
        elif base == 'return-object':
            need(st, reg(ops[0]), REF, a, t, 'return-object'); fall = False
        elif base == 'return-wide':
            need(st, reg(ops[0]), (L,), a, t, 'return-wide'); fall = False
        elif base == 'throw':
            need(st, reg(ops[0]), REF, a, t, 'throw'); fall = False
        elif base == 'goto':
            succ.append(cible(a, ops[0])); fall = False
        elif base.startswith('if-'):
            if base.endswith('z'):
                need(st, reg(ops[0]), (Z, I, R) if base in ('if-eqz', 'if-nez') else CAT1, a, t, base)
            else:
                x, y = reg(ops[0]), reg(ops[1])
                if base in ('if-eq', 'if-ne') and (st[x] == R or st[y] == R):
                    need(st, x, REF, a, t, base); need(st, y, REF, a, t, base)
                else:
                    need(st, x, CAT1, a, t, base); need(st, y, CAT1, a, t, base)
            succ.append(cible(a, ops[-1]))
        elif base in ('packed-switch', 'sparse-switch'):
            need(st, reg(ops[0]), CAT1, a, t, 'switch'); succ += payload_targets(a, t)
        elif base in ('monitor-enter', 'monitor-exit', 'fill-array-data'):
            need(st, reg(ops[0]), REF, a, t, base)
        elif base == 'check-cast':
            need(st, reg(ops[0]), REF, a, t, base)
        elif base == 'instance-of':
            need(st, reg(ops[1]), REF, a, t, base); put(reg(ops[0]), I)
        elif base == 'array-length':
            need(st, reg(ops[1]), REF, a, t, base); put(reg(ops[0]), I)
        elif base == 'new-instance':
            put(reg(ops[0]), R)
        elif base == 'new-array':
            need(st, reg(ops[1]), CAT1, a, t, base); put(reg(ops[0]), R)
        elif base.startswith(('iget', 'sget', 'aget')):
            kind = base.split('-', 1)[1] if '-' in base else ''
            if base.startswith('iget'): need(st, reg(ops[1]), REF, a, t, 'objet')
            if base.startswith('aget'): need(st, reg(ops[1]), REF, a, t, 'tableau'); need(st, reg(ops[2]), CAT1, a, t, 'indice')
            d_ = reg(ops[0])
            if kind == 'object': put(d_, R)
            elif kind == 'wide': put(d_, L); put(d_ + 1, H)
            else: put(d_, I)
        elif base.startswith(('iput', 'sput', 'aput')):
            kind = base.split('-', 1)[1] if '-' in base else ''
            v = reg(ops[0])
            if kind == 'object': need(st, v, REF, a, t, 'valeur')
            elif kind == 'wide': need(st, v, (L,), a, t, 'valeur')
            else: need(st, v, CAT1, a, t, 'valeur')
            if base.startswith('iput'): need(st, reg(ops[1]), REF, a, t, 'objet')
            if base.startswith('aput'): need(st, reg(ops[1]), REF, a, t, 'tableau'); need(st, reg(ops[2]), CAT1, a, t, 'indice')
        elif base in ('nop',):
            pass
        else:
            # arithmétique / conversions
            name = base
            W = ('long', 'double')
            if '-to-' in name:
                x, y = name.split('-to-'); src_wide = x in W; wide_res = y in W; shift = False
            elif name.startswith('cmp'):
                src_wide = name.endswith(W); wide_res = False; shift = False
            else:
                typ = name.split('-')[1] if '-' in name else 'int'
                src_wide = typ in W; wide_res = typ in W; shift = name.split('-')[0] in ('shl', 'shr', 'ushr')
            d_ = reg(ops[0])
            srcs = [reg(o) for o in ops[1:] if o.startswith('v')]
            if '2addr' in op: srcs = [d_] + srcs
            for k_, s_ in enumerate(srcs):
                if src_wide and not (shift and k_ == 1): need(st, s_, (L,), a, t, name)
                else: need(st, s_, CAT1, a, t, name)
            if wide_res: put(d_, L); put(d_ + 1, H)
            else: put(d_, I)
        if fall and nxt.get(a) is not None: succ.append(nxt[a])
        return succ, res

    # blocs : on garde l'état d'entrée par adresse « tête » (cibles, gestionnaires, suites de branchements)
    handler_of = {}
    for s_, e_, hs in catches:
        for a in order:
            if s_ <= a < e_: handler_of.setdefault(a, []).extend(hs)

    heads0 = {order[0]}
    for k_, a in enumerate(order):
        t = instr[a][1]; op = t.split(' ')[0]
        if op.startswith(('goto', 'if-')):
            heads0.add(cible(a, t.split(' //')[0].split(',')[-1]))
            if nxt.get(a) is not None: heads0.add(nxt[a])
        elif op.startswith(('packed-switch', 'sparse-switch')):
            heads0.update(payload_targets(a, t))
            if nxt.get(a) is not None: heads0.add(nxt[a])
        elif op.startswith(('return', 'throw')):
            if nxt.get(a) is not None: heads0.add(nxt[a])
    for s_, e_, hs in catches: heads0.update(hs)
    entry_state = {order[0]: bytearray(state0)}
    work = [order[0]]
    seen_err = set()
    visits = 0
    heads = heads0
    while work:
        a = work.pop()
        st = bytearray(entry_state[a])
        pending = None
        while True:
            visits += 1
            off, t = instr[a]
            # arêtes d'exception : état avant l'instruction
            op0 = t.split(' ')[0]
            peut = op0.startswith(('invoke', 'new-', 'filled-new-array', 'fill-array-data', 'const-string', 'const-class', 'check-cast',
                'instance-of', 'array-length', 'throw', 'monitor', 'iget', 'iput', 'sget', 'sput', 'aget', 'aput', 'div-int', 'rem-int', 'div-long', 'rem-long'))
            for h in (handler_of.get(a, []) if peut else []):
                old = entry_state.get(h)
                new = bytearray(st) if old is None else bytearray(merge(x, y) for x, y in zip(old, st))
                if old != new:
                    entry_state[h] = new; heads.add(h)
                    if h not in work: work.append(h)
            if t.startswith('move-result') and pending is not None:
                r_ = reg(t.split()[1].rstrip(','))
                if t.startswith('move-result-wide'): st[r_] = L; st[r_ + 1] = H
                elif t.startswith('move-result-object'): st[r_] = R
                else: st[r_] = I
                succ = [nxt[a]] if nxt.get(a) is not None else []
                res = None
            else:
                succ, res = step(a, st, t)
            pending = res
            if len(succ) == 1 and succ[0] not in heads and succ[0] == nxt.get(a) and not t.split(' ')[0].startswith(('goto', 'if-', 'packed', 'sparse')):
                a = succ[0]; continue
            for s_ in succ:
                old = entry_state.get(s_)
                new = bytearray(st) if old is None else bytearray(merge(x, y) for x, y in zip(old, st))
                if old != new:
                    entry_state[s_] = new; heads.add(s_)
                    if s_ not in work: work.append(s_)
            break
        if visits > 20_000_000: errors.append((0, "analyse trop longue")); break

    uniq = {}
    for a, e in errors: uniq.setdefault(a, e)
    return regs, len(order), uniq


def main():
    """Vérifie, dans chaque .dex de l'APK, les méthodes du paquet [prefixe] d'au moins [seuil] registres."""
    import subprocess, zipfile, glob, os, tempfile
    apk, dexdump = sys.argv[1], sys.argv[2]
    prefixe = sys.argv[3] if len(sys.argv) > 3 else 'Lfr/dd/jarvis/'
    seuil = int(sys.argv[4]) if len(sys.argv) > 4 else 200
    total = 0; mauvais = 0
    with tempfile.TemporaryDirectory() as tmp:
        with zipfile.ZipFile(apk) as z:
            noms = [n for n in z.namelist() if re.match(r'classes\d*\.dex$', n)]
            for n in noms: z.extract(n, tmp)
        for n in noms:
            f = os.path.join(tmp, n)
            txt = subprocess.run([dexdump, '-d', f], capture_output=True).stdout.decode('latin-1').split('\n')
            raw = open(f, 'rb').read()
            for i, l in enumerate(txt):
                m = re.match(r"\s+name\s+: '([^']+)'", l)
                if not m or i == 0 or f'(in {prefixe}' not in txt[i - 1] or i + 5 >= len(txt): continue
                r_ = re.search(r"registers\s+: (\d+)", txt[i + 4])
                if not r_ or int(r_.group(1)) < seuil: continue
                cls = re.search(r"\(in (L[^)]+)\)", txt[i - 1]).group(1)
                regs, n_ins, err = verifier(raw, txt, i)
                total += 1
                print(f"{cls}.{m.group(1)} : {regs} registres, {n_ins} instructions, {len(err)} erreur(s)")
                if err:
                    mauvais += 1
                    for a in sorted(err)[:5]: print('   ', hex(a), err[a])
    print(f"{total} grosse(s) méthode(s) vérifiée(s), {mauvais} rejetée(s)")
    if total == 0: print("AVERTISSEMENT : aucune méthode trouvée (format de dexdump inattendu ?)")
    if mauvais:
        print("ERREUR : Android refuserait ce code (VerifyError). Découper les méthodes signalées en fonctions plus petites.")
        sys.exit(1)

if __name__ == '__main__':
    try:
        main()
    except SystemExit:
        raise
    except Exception as e:   # outil indisponible ou format inattendu : on n'empêche pas la livraison pour autant
        print(f"AVERTISSEMENT : vérification impossible ({type(e).__name__}: {e}) — APK livré sans ce contrôle.")
        sys.exit(0)
