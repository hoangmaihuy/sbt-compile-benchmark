#!/usr/bin/env bash
R=$(cd "$(dirname "$0")/.." && pwd)
cd "$R" || exit 1
OUT=$R/local/parzip-trace-matrix.txt
: > "$OUT"
{
  echo "sbt IO.jarParallel / IO.zipParallel — REALISTIC class sizes (scale-big)"
  echo "  PZBASE-T = develop @ $(git -C ~/Work/sbt-forked-2 rev-parse --short HEAD), io 1.12.2, IO.jar / IO.zip"
  echo "  PZPAR-T  = same + io 1.13.0, IO.jarParallel / IO.zipParallel"
  echo "  entry sizes fitted to ~/Work/stargazer: mean 9.77 median 3.72 p90 20.15 KiB, deflate 3.09:1"
  echo "  (stargazer itself: mean 9.21 median 3.53 p90 19.55 KiB, deflate 3.19:1)"
  echo "  81 modules, 642 entries and 6.1 MiB per module, 0.48 GiB total"
  echo "  host: $(sysctl -n hw.ncpu) cpus, $(uname -sr), $(java -version 2>&1 | head -1)"
  echo
} >> "$OUT"
tools/pairtrace.sh ""                                                "A exportJars=false"             tA 3 "$OUT"
tools/pairtrace.sh "-Dscale.exportJars=true"                         "B exportJars=true"              tB 3 "$OUT"
tools/pairtrace.sh "-Dscale.exportJars=true -Dscale.pipelining=true" "C exportJars=true + pipelining"  tC 3 "$OUT"
echo "DONE" >> "$OUT"
