import re, sys, collections

# Aggregate sbt's --timings report by KEY (summing across projects), so the question
# "which task is the overhead" is answered per key rather than per project.
tot = collections.Counter()
cnt = collections.Counter()
wall = None
for line in open(sys.argv[1], errors="replace"):
    m = re.match(r"\[info\]\s+Total time:\s+(\d+) ms", line)
    if m:
        wall = int(m.group(1)); continue
    m = re.match(r"\[info\]\s+(\S.*?)\s+:\s+(\d+) ms", line)
    if not m:
        continue
    name, ms = m.group(1), int(m.group(2))
    parts = [p.strip() for p in name.split("/")]
    key = " / ".join(parts[1:]) if len(parts) > 1 else name
    tot[key] += ms
    cnt[key] += 1

label = sys.argv[2] if len(sys.argv) > 2 else sys.argv[1]
grand = sum(tot.values())
print(f"\n== {label}   (wall {wall} ms, task time {grand} ms across parallel workers)")
print(f"{'task key':<42}{'tasks':>7}{'total ms':>10}{'share':>8}")
for k, v in tot.most_common(10):
    print(f"{k:<42}{cnt[k]:>7}{v:>10}{100*v/grand:>7.0f}%")
