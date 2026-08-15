import re, sys, collections

# Emit a markdown table of sbt --timings aggregated per KEY (summed across projects).
# usage: keymd.py <timings.log> "<label>" [rows]
tot, cnt, wall = collections.Counter(), collections.Counter(), None
for line in open(sys.argv[1], errors="replace"):
    m = re.match(r"\[info\]\s+Total time:\s+(\d+) ms", line)
    if m:
        wall = int(m.group(1)); continue
    m = re.match(r"\[info\]\s+(\S.*?)\s+:\s+(\d+) ms", line)
    if not m:
        continue
    parts = [p.strip() for p in m.group(1).split("/")]
    key = " / ".join(parts[1:]) if len(parts) > 1 else m.group(1)
    tot[key] += int(m.group(2)); cnt[key] += 1

rows = int(sys.argv[3]) if len(sys.argv) > 3 else 15
grand = sum(tot.values())
print(f"\n**{sys.argv[2]}** — wall {wall/1000:.1f} s, task time {grand/1000:.1f} s across parallel workers, "
      f"{sum(cnt.values())} task executions over {len(tot)} keys\n")
print("| task key | tasks | total ms | share |")
print("| --- | --- | --- | --- |")
shown = 0
for k, v in tot.most_common(rows):
    print(f"| `{k}` | {cnt[k]} | {v:,} | {100*v/grand:.0f} % |")
    shown += v
rest = grand - shown
if rest > 0:
    print(f"| _remaining {len(tot)-rows} keys_ | — | {rest:,} | {100*rest/grand:.0f} % |")
