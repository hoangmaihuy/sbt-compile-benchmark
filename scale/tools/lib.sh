# Shared helpers for the measurement scripts. Sourced, not executed.
# Everything here avoids GNU-vs-BSD and macOS-vs-Linux differences so the rig runs anywhere
# with bash, a JDK, sbt and python3.

# The sbt launcher: prefer the one bundled at the repo root (no install needed), else $PATH.
# Override with SBT=/path/to/sbt.
_repo_root=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
if [ -z "$SBT" ]; then
  if [ -x "$_repo_root/sbt" ]; then SBT="$_repo_root/sbt"; else SBT=sbt; fi
fi
export SBT

# In-place sed that works with both GNU sed (-i) and BSD/macOS sed (-i '').
sed_i() { # sed_i <expr> <file>
  if sed --version > /dev/null 2>&1; then sed -i "$1" "$2"; else sed -i '' "$1" "$2"; fi
}

# Wall-clock timing without /usr/bin/time, which some distributions do not install.
# Prints seconds with two decimals; the command's own output goes to <logfile>.
timed() { # timed <logfile> <cmd...>
  python3 - "$@" <<'PY'
import subprocess, sys, time
log, cmd = sys.argv[1], sys.argv[2:]
with open(log, "w") as f:
    t = time.time()
    r = subprocess.run(cmd, stdout=f, stderr=subprocess.STDOUT)
print(f"{time.time() - t:.2f}")
sys.exit(r.returncode)
PY
}

# Output-tree state. No sbt/Scala version is hardcoded: sbt 2 writes
# target/out/<platform>/<scala-version>/<module>/classes, and these only assume "*/classes/*".
symlink_count() { find target -path '*/classes/*' -type l 2>/dev/null | wc -l | tr -d ' '; }
file_count() { find target -path '*/classes/*' ! -type d 2>/dev/null | wc -l | tr -d ' '; }
jar_count() { find target -name '*.jar' 2>/dev/null | wc -l | tr -d ' '; }

# Which modules actually recompiled (sbt prints two lines per module, so counting lines doubles it).
recompiled() { # recompiled <logfile>
  grep -E "compiling" "$1" 2>/dev/null | sed 's/.*\[\([a-zA-Z0-9_-]*\)\].*/\1/' | sort -u | tr '\n' ' '
}

# Replace every symlinked output with a copy of its target, leaving paths and bytes identical.
dereference_outputs() {
  python3 - . <<'PY'
import os, pathlib, shutil, sys
n = 0
for p in pathlib.Path(sys.argv[1], "target").rglob("*"):
    if p.is_symlink() and os.sep + "classes" + os.sep in str(p):
        t = os.path.realpath(p)
        p.unlink()
        shutil.copy2(t, p)
        n += 1
print(f"   dereferenced {n} symlinks")
PY
}

# PID of the sbt server for this directory. $SBT_PID overrides; otherwise ask the JVM tools,
# reading the working directory from /proc where it exists and falling back to lsof.
sbt_pid() {
  if [ -n "$SBT_PID" ]; then echo "$SBT_PID"; return 0; fi
  for p in $(jps -l 2>/dev/null | grep -E 'sbt-launch|xsbt\.boot' | awk '{print $1}'); do
    if [ -r "/proc/$p/cwd" ]; then
      cwd=$(readlink "/proc/$p/cwd" 2>/dev/null)
    else
      cwd=$(lsof -a -p "$p" -d cwd -Fn 2>/dev/null | grep '^n' | cut -c2-)
    fi
    if [ "$cwd" = "$PWD" ]; then echo "$p"; return 0; fi
  done
  return 1
}

require() { # require <cmd> [hint]
  command -v "$1" > /dev/null 2>&1 || { echo "error: '$1' not found on PATH${2:+ ($2)}"; exit 127; }
}

require_java() {
  command -v java > /dev/null 2>&1 || { echo "error: no 'java' on PATH — a JDK 17+ is required"; exit 127; }
}
