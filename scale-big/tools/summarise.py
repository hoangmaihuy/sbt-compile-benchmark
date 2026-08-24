#!/usr/bin/env python3
"""Turn a pairtrace log into paired medians per config/scenario.

Compares the two versions on time spent INSIDE IO.jar / IO.zip (the component the change touches)
and on wall clock (what a user feels). Discarded attempts are ignored: only the retry that produced
a valid measurement is kept, which is the last line for a given (rep, version, scenario)."""
import re, sys, statistics, collections

BASE, PAR = "2.1.0-PZBASE-T", "2.1.0-PZPAR-T"
row = re.compile(
    r"rep(\d+)\s+(\S+)\s+(cold|noop|leaf|deep)\s+wall=\s*([\d.]+)s\s+"
    r"zip\s+(\d+)call\s+(\d+)ms\s+([\d.]+)MiB\s+jar\s+(\d+)call\s+(\d+)ms\s+([\d.]+)MiB"
)

def parse(path):
    cfg, data = None, collections.OrderedDict()
    for line in open(path):
        if line.startswith("== "):
            cfg = line[3:].split("  [")[0].strip()
            data.setdefault(cfg, {})
            continue
        m = row.search(line)
        if not m or cfg is None:
            continue
        rep, ver, sc, wall, zc, zms, zmb, jc, jms, jmb = m.groups()
        # later line for the same key replaces an earlier discarded attempt
        data[cfg][(sc, ver, rep)] = dict(
            wall=float(wall), zc=int(zc), zms=int(zms), zmb=float(zmb),
            jc=int(jc), jms=int(jms), jmb=float(jmb))
    return data

def med(xs):
    return statistics.median(xs) if xs else float("nan")

def pct(b, p):
    return "    n/a" if not b or b != b or b == 0 else f"{100.0*(p-b)/b:+6.1f}%"

for path in sys.argv[1:]:
    data = parse(path)
    for cfg, cells in data.items():
        print(f"\n== {cfg}")
        print(f"{'scenario':<8}{'calls z/j':>10}{'zip+jar ms base':>17}{'par':>8}{'delta':>9}"
              f"{'wall base':>11}{'par':>8}{'delta':>9}{'reps':>6}")
        for sc in ("cold", "noop", "leaf", "deep"):
            def pick(v, f):
                return [r[f] for (s, ver, _), r in cells.items() if s == sc and ver == v]
            bw, pw = pick(BASE, "wall"), pick(PAR, "wall")
            if not bw and not pw:
                continue
            bc = [z + j for z, j in zip(pick(BASE, "zms"), pick(BASE, "jms"))]
            pc = [z + j for z, j in zip(pick(PAR, "zms"), pick(PAR, "jms"))]
            zc, jc = med(pick(BASE, "zc")), med(pick(BASE, "jc"))
            print(f"{sc:<8}{f'{zc:.0f}/{jc:.0f}':>10}{med(bc):>17.0f}{med(pc):>8.0f}{pct(med(bc), med(pc)):>9}"
                  f"{med(bw):>11.2f}{med(pw):>8.2f}{pct(med(bw), med(pw)):>9}"
                  f"{f'{len(bw)}/{len(pw)}':>6}")
