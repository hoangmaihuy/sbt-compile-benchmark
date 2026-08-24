# Helpers for the parallel zip/jar experiment. Sourced, not executed. Requires lib.sh.

# `sbt shutdown` returns before the server is gone, and the server socket is keyed by the project
# directory rather than the sbt version, so the next command can land on the previous version's
# dying server. Wait for it to actually go away.
stop_server() {
  "$SBT" shutdown > /dev/null 2>&1
  local i=0
  while [ -f project/target/active.json ] && [ "$i" -lt 60 ]; do
    sleep 0.5
    i=$((i + 1))
  done
  [ -f project/target/active.json ] && echo "WARN: server still active after shutdown" >&2
  return 0
}

# Boot a server with the given flags and refuse to continue unless it reports the expected version.
# Also gets the first-command-after-boot out of the way, which is never representative.
boot_server() { # boot_server <expected-version> "<-D flags>"
  local want=$1 flags=$2 got
  got=$("$SBT" -batch -no-colors $flags "print sbtVersion" 2>/dev/null | tr -d ' \t' | grep -E "^[0-9]" | tail -1)
  if [ "$got" != "$want" ]; then
    echo "FATAL: server reports sbt '$got', expected '$want'" >&2
    return 1
  fi
  return 0
}

# Switch version, restart cleanly, verify identity.
use_version() { # use_version <version> "<-D flags>"
  echo "sbt.version=$1" > project/build.properties
  stop_server
  boot_server "$1" "$2"
}
