# sbt build-overhead measurement rig

Two sbt builds and a small set of tools for measuring what a **no-op** and a **one-line-edit** build cost on
a large sbt 2.x workspace, and for attributing that cost to individual tasks.

**Findings live in [REPORT.md](REPORT.md).** This file is how to re-run the measurements.

```
sbt             bundled sbt launcher (official v2.0.6) — no sbt installation required
scale/          81-module workspace, 162,003 output files — the build the report measures
scale/tools/    matrix driver, benchmark driver, profiler driver, timing aggregation
                lib.sh holds the portable helpers (timing, in-place sed, tree state, pid lookup)
build.sbt       small probe build (top level) for mechanism-level questions
```

## Requirements

- JDK 17+ (measurements in the report used JDK 25.0.4), plus `bash` and `python3` on `PATH`.
  **sbt itself is bundled** — `./sbt` at the repo root is the official v2.0.6 launcher, which downloads what
  it needs on first run, so nothing has to be installed. The scripts pick it up automatically; override with
  `SBT=/path/to/sbt`.
  python3 does the wall-clock timing so the scripts don't depend on `/usr/bin/time`, which some
  distributions omit, and GNU and BSD `sed` are both handled. The only OS-specific code is in
  `scale/tools/lib.sh`.
- **Heap**: `scale/.jvmopts` sets `-Xmx16G`. Less than ~8 G makes the 81-module build thrash in GC and it may
  not finish; sbt's own GC monitor will warn.
- **Disk**: the scale build writes ~250 MB of outputs, and every distinct build state you measure adds blobs
  to the action cache (`~/Library/Caches/sbt/v2/cas` on macOS). Expect several GB if you iterate.
- Optional, for CPU profiles: [async-profiler](https://github.com/async-profiler/async-profiler)
  (`asprof`, `jfrconv` on `PATH`).

## The build under test

`scale/build.sbt` is generated to a fixed shape: 81 modules as three chains of depth 27, plus `app`
depending on the three chain tips, so `app`'s classpath carries all 81 class directories. Each module emits
1,000 classes into a deep package tree (~2,000 output files).

To resize it, edit the constants at the top of the generator invocation in the report's method section, or
change `SourcesPerModule` / `ClassesPerSource` in `scale/build.sbt` and delete `scale/target`. Keep the
dependency graph's **path count** small: a layered graph where every module depends on a whole previous layer
has exponentially many paths and sbt's classpath computation never finishes.

```bash
cd scale
../sbt "app/Compile/compile"     # first build: ~60 s
```

## Running one measurement

Everything measures the same command; only the state before it differs.

```bash
../sbt -batch -no-colors "app/Compile/compile"       # time it however you like, or:
. tools/lib.sh && timed local/run.log "$SBT" -batch -no-colors "app/Compile/compile"
```

`timed <logfile> <cmd…>` prints wall seconds and sends the command's output to the log.

| scenario | prepare | expected to recompile |
| --- | --- | --- |
| no-op | nothing | nothing |
| edit leaf | `sed_i "s/def v: Int = [0-9]*/def v: Int = $RANDOM/" app/src/main/scala/EditApp.scala` | `app` |
| edit deep dep | `sed_i "s/def v: Int = [0-9]*/def v: Int = $RANDOM/" m1/src/main/scala/Edit.scala` | `m1` |

(`sed_i` comes from `. tools/lib.sh` and picks the right in-place syntax for GNU or BSD sed; any editor
will do just as well — the point is to change the integer literal.)

Those two files exist purely as edit targets — the generated sources are rewritten on every run, so editing
them has no effect. Use a fresh random value per run so no run replays a cached edit.

Always verify what really recompiled:

```bash
grep -E "compiling" local/run.log | sed 's/.*\[\([a-z0-9]*\)\].*/\1/' | sort -u
```

`grep -c compiling` counts **two** lines per module (`compiling …`, `done compiling`), so it reports double.

### The whole set at once

```bash
tools/matrix.sh 2.0.6        # the entire matrix, unattended: writes local/matrix-results.txt
```

That walks all four configurations — {real files, cache-restored} × {exportJars false, true} — running the
three scenarios three times each plus a per-task timing pass, and appends 12 per-key tables at the end. It
takes ~30-40 minutes, most of which is the slowness being measured. For one configuration only:

```bash
tools/editbench2.sh 2.0.6 ""                        "2.0.6, exportJars=false"
tools/editbench2.sh 2.0.6 "-Dscale.exportJars=true" "2.0.6, exportJars=true"
```

It pins `project/build.properties` to the given sbt version — pass a locally published one (`sbt publishLocal`
in an sbt clone) to compare against your own build — restarts the server, discards a warm run, then
runs all three scenarios three times each and prints the wall times.

## Tree state — the variable that matters most

The same build is ~5× slower when its outputs were restored from the action cache, because restored files are
symlinks into the cache and walking them costs an extra `stat` each. Always record which state you measured:

```bash
find target -path '*/classes/*' -type l | wc -l     # 0 = real files, 162003 = fully restored
```

```bash
# real files: just build normally (or dereference, below)
../sbt "app/Compile/compile"

# cache-restored: clean, then let the cache repopulate target/
../sbt clean && ../sbt "app/Compile/compile"
```

After `clean`, check the restore recompiled nothing. If some modules do recompile (the cache has no entry for
your current sources yet), run `clean` and compile once more — the second round is a pure restore.

To isolate symlink cost, dereference in place — same paths, same bytes:

```bash
. tools/lib.sh && dereference_outputs
```

## Attributing the time to tasks

```bash
sbt shutdown                                                              # flags reach the server only at start
../sbt -Dsbt.task.timings=true "app/Compile/compile" > local/warm.log 2>&1
../sbt -Dsbt.task.timings=true "app/Compile/compile" > local/noop.log 2>&1
python3 tools/keymd.py local/noop.log "no-op" 12                          # markdown table, per key
python3 tools/keysum.py local/noop.log "no-op"                            # plain-text variant
```

sbt reports per project; `keymd.py` sums each key across all 82 projects. Timers run from `beforeWork` to
`afterWork`, so a figure is that task's **own** work — dependencies and queueing excluded — and the totals
exceed wall time because tasks run in parallel.

For a Chrome trace instead (task spans, threads, critical path):

```bash
../sbt shutdown
../sbt -Dsbt.traces=true "app/Compile/compile"
sbt shutdown                      # the trace is written by a shutdown hook
open target/traces/build.trace    # or load it in https://ui.perfetto.dev
```

## CPU profile

```bash
tools/profedit.sh edit-run        # edits m1, profiles one compile, writes local/edit-run.collapsed
```

Then aggregate, e.g. the heaviest leaves and the sbt call sites:

```bash
awk '{n=$NF; $NF=""; print n, $0}' local/edit-run.collapsed | sort -rn | head -20
```

For lambda line numbers (`sbt.Defaults$$$Lambda…` is otherwise unidentifiable):

```bash
asprof -e cpu -d 40 -f local/prof.jfr <pid>
jfrconv --lines local/prof.jfr local/flame.html
```

Pick the event deliberately: this workload is largely syscall-bound, so `-e wall` shows blocking that
`-e cpu` misses. Find the server pid with `jps -l` — several sbt servers can coexist, one per launcher and
version, and attaching to the wrong one profiles an idle JVM.

## Counting directory conversions

The conversion counts in the report come from an sbt built with a logging `FileConverter`. To reproduce,
clone sbt, replace `Defaults.scala`'s `fileConverter :=` with:

```scala
fileConverter := {
  val under = MappedFileConverter(rootPaths.value, allowMachinePath.value)
  if (!java.lang.Boolean.getBoolean("sbt.dirwalk.trace")) under
  else new xsbti.FileConverter {
    def toPath(ref: xsbti.VirtualFileRef): java.nio.file.Path = under.toPath(ref)
    def toVirtualFile(path: java.nio.file.Path): xsbti.VirtualFile = {
      val t0 = System.nanoTime()
      val vf = under.toVirtualFile(path)
      val ms = (System.nanoTime() - t0) / 1000000L
      val out = new java.io.FileWriter(
        System.getProperty("sbt.dirwalk.trace.file", "/tmp/dirwalk.log"), true)
      try out.write(s"[dirwalk] ${ms}ms $path\n") finally out.close()
      vf
    }
  }
}
```

then publish it and point the build at it:

```bash
# in the sbt clone: set a NEW version (the launcher caches boot jars by version), skip scaladoc
printf '\nThisBuild / packageDoc / publishArtifact := false\nThisBuild / Compile / doc / sources := Nil\n' >> build.sbt
sbt publishLocal

# in scale/
echo "sbt.version=<that version>" > project/build.properties
../sbt shutdown
sbt -Dsbt.dirwalk.trace=true -Dsbt.dirwalk.trace.file=$PWD/local/dw.log "app/Compile/compile"   # warm
sbt "app/Compile/compile"                                                                       # measured
```

Then split the log by path kind (jars are ~free, directories are not); the report's table counts conversions
per `*/classes` directory.

## Gotchas

- **`sbt shutdown` before changing `sbt.version` or any `-D`.** A running server keeps the flags and version
  it started with, and a client-side `-D` silently does nothing. `jcmd <pid> VM.system_properties` confirms
  what the server actually has.
- **Republishing the same sbt version changes nothing** — the launcher caches boot jars by version. Bump it.
- **`sys.props` inside a task body** reads the *server's* properties. Build flags like `scale.exportJars` are
  read into settings at load time, which is why they need a server restart.
- **Switching `sbt.version` does not invalidate the action cache** (`cacheVersion` defaults to `0` and does
  not include the sbt version), so different sbt builds share one warm cache — convenient, but it also means
  you may be measuring another build's leftovers. `-Dsbt.cacheversion=<n>` gives a disjoint keyspace.
- **Warm vs cold is a different experiment.** Discard the first run after any server start.

## The probe build (top level)

Separate, minimal build for mechanism-level questions, independent of the 81-module workspace:

```bash
sbt "app/makeTree"                    # synthetic 50,000-file tree (-Drepro.files=<n>)
sbt "realistic/proveReuse"            # are classpath entries already converted VirtualFiles?
sbt "realistic/keyCost"               # what serialising each classpath entry into the cache key costs
sbt "realistic/dirCostSplit"          # directory listing cost vs content-hashing cost, separately
sbt "app/mechanism"                   # how a directory ref hashes: cost, memoisation, content-sensitivity
sbt "app/memoSoundness"               # whether an mtime-based memo on a directory would be sound
sbt "soloSmall/Compile/compile"       # no-op cost vs a project's OWN output size (100 files)
sbt "soloBig/Compile/compile"         # ... the same with 8,000 files
```
