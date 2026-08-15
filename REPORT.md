# sbt 2.x incremental-build overhead: measurements and root causes

What a no-op and a one-line-edit build cost on a large sbt 2.x workspace, where the time goes per task, and
which mechanisms are responsible.

Baseline: **sbt `develop` @ `1d6d6ea66`**, built and published locally as `2.1.0-SNAPSHOT`, unmodified.
Every number below comes from one measurement run of `tools/matrix.sh` on an idle machine, plus one
instrumented run for the conversion counts in §4.

---

## 1. Method

### The build under test — [`scale/`](scale/)

81 modules `m1`…`m81` arranged as **three chains of depth 27**, each module depending only on its
predecessor, plus one aggregate consumer:

```
m1  <- m2  <- … <- m27  ┐
m28 <- m29 <- … <- m54  ├─ app.dependsOn(m27, m54, m81)
m55 <- m56 <- … <- m81  ┘
```

So `app`'s transitive compile classpath carries **all 81 class directories**, `m27`'s carries 26, `m2`'s
carries 1. Depth is deliberate: a flat graph does not reproduce the effect. (A layered graph where every
module depends on a whole previous layer is worse than useless — the dependency *path* count becomes
exponential and sbt's classpath computation never finishes.)

Each module generates 40 sources × 25 top-level classes = 1,000 classes, emitted into a deep package tree
(`com.example.repro.mN.pS`), giving ~2,000 output files per module (`.class` + `.tasty`) and **162,003 output
files** in total. Those dimensions were chosen to match a large private Scala 3 / Scala.js workspace whose
app module carries 81 class directories and 163,372 files on its compile classpath.

Two hand-written files exist purely to be edited (generated sources are rewritten every run, so they cannot
serve as edit targets):

- `app/src/main/scala/EditApp.scala` — in `app`, which has **no dependents**
- `m1/src/main/scala/Edit.scala` — in `m1`, the root of chain 1, with **26 downstream modules plus `app`**

### The command measured

Every scenario measures the same command, always from the `scale/` directory:

```bash
/usr/bin/time -p sbt -batch -no-colors "app/Compile/compile"
```

Reported figures are the `real` wall time, three runs, after one discarded warm run. `tools/matrix.sh` runs
the entire matrix unattended and writes `local/matrix-results.txt`; every step it performs is one of the
commands documented in [README.md](README.md).

### The three scenarios

| scenario | what is done first | what actually recompiles |
| --- | --- | --- |
| **no-op** | nothing | nothing (verified: zero `compiling` lines) |
| **edit leaf** | `sed -i '' "s/def v: Int = [0-9]*/def v: Int = $RANDOM/" app/src/main/scala/EditApp.scala` | **`app` only** |
| **edit deep dep** | the same `sed` on `m1/src/main/scala/Edit.scala` | **`m1` only** |

A fresh random value is substituted before each run, so no run replays a cached edit. Both edits change a
method **body**, not a signature: zinc's name hashing invalidates nothing downstream, which is why exactly one
module compiles. Verify per run with

```bash
grep -E "compiling" local/<log> | sed 's/.*\[\([a-z0-9]*\)\].*/\1/' | sort -u
```

— note that `grep -c compiling` counts **two** lines per module (`compiling …` and `done compiling`).

What the deep edit does do is change `m1`'s *output*, which changes the compile cache key of all 26 downstream
modules and `app` — see §6.

### The two tree states

The state of `target/` turns out to matter more than any other variable, so every scenario is measured in
both:

| state | how it is produced | check |
| --- | --- | --- |
| **real files** | a normal build; outputs are the files zinc wrote | `find target -path '*/classes/*' -type l \| wc -l` → 0 |
| **cache-restored** | `sbt clean` then one `sbt "app/Compile/compile"`, which restores all outputs from the action cache and recompiles nothing | → 162,003 symlinks |

### Conditions

- **The machine was otherwise idle**: no other sbt servers, no IDE/BSP server, no application servers — all
  JVMs stopped and verified with `jps` before the run. One caveat: an MDM security extension consumed roughly
  one core throughout. It is constant across cells, so comparisons hold, but absolute figures carry it.
- `sbt shutdown` before every configuration change, because a running server keeps the `sbt.version` and
  `-D` flags it was started with. `-Dscale.exportJars=true` and `-Dsbt.task.timings=true` are passed on every
  invocation of a configuration.
- Switching `sbt.version` does **not** invalidate the action cache — `cacheVersion` defaults to `0` and does
  not include the sbt version — so all versions measured here share one warm cache.
- Environment: JDK 25.0.4 (Homebrew OpenJDK), macOS 26.6.1, arm64, APFS, `-Xmx16G` (`scale/.jvmopts`).
  Content-addressed store at measurement time: 57 GB, 943,962 blobs.

---

## 2. The headline numbers

`sbt "app/Compile/compile"`, three runs each, on an idle machine:

| tree state | `exportJars` | no-op | edit leaf (`app`) | edit deep dep (`m1`) |
| --- | --- | --- | --- | --- |
| real files | `false` | 7.35 / 7.15 / 7.14 s | 9.61 / 8.70 / 8.68 s | 22.12 / 21.33 / 20.71 s |
| real files | `true` | **5.81 / 5.45 / 5.57 s** | **6.26 / 5.72 / 5.45 s** | **11.53 / 11.61 / 11.40 s** |
| **cache-restored** | `false` | **39.47 / 35.79 / 36.77 s** | **57.02 / 50.66 / 48.69 s** | **82.17 / 64.28 / 64.98 s** |
| cache-restored | `true` | 12.82 / 13.20 / 12.72 s | 13.85 / 13.37 / 12.89 s | 22.67 / 20.60 / 21.21 s |

Three observations drive everything below:

1. **The state of the output tree matters more than anything else.** The same build, same files, same sbt is
   **5× slower** when its outputs were restored from the action cache rather than compiled locally
   (7.15 s → 35.79 s on a no-op).
2. **The work is not compilation.** In the worst row, changing one method body — recompiling exactly one
   module of 82 — takes over a minute. The rest is build-system overhead proportional to the size of the
   outputs, not to the size of the change.
3. **A cache-restored tree with jars costs about the same as a freshly compiled tree with directories**
   (21.21 s vs 20.71 s on a deep edit; 12.72 s vs 7.14 s on a no-op). Exporting jars buys back roughly what
   the symlink surcharge costs.

---

## 3. Where the time goes, per command

`-Dsbt.task.timings=true`, aggregated by key across all projects (sbt reports per project; these tables sum
each key over the 82 projects). Task timers run from `beforeWork` to `afterWork`, so each figure is that
task's **own** work — dependencies and queueing excluded — and totals exceed wall time because tasks run in
parallel. Reproduce with:

```bash
cd scale && sbt shutdown
sbt -Dsbt.task.timings=true "app/Compile/compile" > local/warm.log 2>&1   # server starts with the flag
sbt -Dsbt.task.timings=true "app/Compile/compile" > local/noop.log 2>&1   # the measured run
python3 tools/keymd.py local/noop.log "no-op" 10                          # aggregate per key
```

### `exportJars := false`, real files

**no-op** — wall 6.8 s, task time 18.5 s across parallel workers, 697 task executions over 23 keys

| task key | tasks | total ms | share |
| --- | --- | --- | --- |
| `Compile / compile / compileOptions` | 82 | 13,988 | 76 % |
| `Compile / managedSources` | 81 | 1,079 | 6 % |
| `Compile / compile / compileInputs2` | 81 | 888 | 5 % |
| `Compile / exportedProducts` | 81 | 862 | 5 % |
| `Compile / compileIncremental` | 82 | 848 | 5 % |
| `update` | 82 | 487 | 3 % |
| `Compile / scalacOptions` | 82 | 151 | 1 % |
| `Compile / unmanagedJars` | 45 | 47 | 0 % |
| `Compile / managedClasspath` | 29 | 29 | 0 % |
| `Compile / internalDependencyClasspath` | 7 | 24 | 0 % |
| _remaining 13 keys_ | — | 80 | 0 % |

**edit leaf (`app`)** — wall 9.1 s, task time 20.5 s, 651 task executions over 17 keys

| task key | tasks | total ms | share |
| --- | --- | --- | --- |
| `Compile / compile / compileOptions` | 82 | 13,582 | 66 % |
| `Compile / compileIncremental` | 82 | 3,369 | 16 % |
| `Compile / managedSources` | 81 | 1,168 | 6 % |
| `Compile / exportedProducts` | 81 | 874 | 4 % |
| `Compile / compile / compileInputs2` | 81 | 874 | 4 % |
| `update` | 82 | 386 | 2 % |
| `Compile / scalacOptions` | 82 | 140 | 1 % |
| `Compile / managedClasspath` | 42 | 42 | 0 % |
| `Compile / unmanagedJars` | 25 | 25 | 0 % |
| `compilers` | 1 | 10 | 0 % |
| _remaining 7 keys_ | — | 26 | 0 % |

**edit deep dep (`m1`)** — wall 21.3 s, task time 32.8 s, 645 task executions over 18 keys

| task key | tasks | total ms | share |
| --- | --- | --- | --- |
| `Compile / compileIncremental` | 82 | 16,049 | 49 % |
| `Compile / compile / compileOptions` | 82 | 13,189 | 40 % |
| `Compile / managedSources` | 81 | 1,220 | 4 % |
| `Compile / compile / compileInputs2` | 81 | 884 | 3 % |
| `Compile / exportedProducts` | 81 | 877 | 3 % |
| `update` | 82 | 361 | 1 % |
| `Compile / scalacOptions` | 82 | 126 | 0 % |
| `Compile / managedClasspath` | 34 | 34 | 0 % |
| `Compile / unmanagedJars` | 17 | 17 | 0 % |
| `Compile / compile` | 7 | 11 | 0 % |
| _remaining 8 keys_ | — | 32 | 0 % |

`compileOptions` costs **13,988 / 13,582 / 13,189 ms** — flat to within 6 % whether the build compiles
nothing, one leaf module, or one deep module. It is per-run work that takes no notice of what changed.
`compileIncremental` is the opposite, tracking invalidation exactly: 848 ms when nothing is invalidated,
3,369 ms for one leaf module, 16,049 ms when 27 modules are (§6).

### `exportJars := false`, cache-restored tree

**no-op** — wall 31.8 s, task time 76.7 s, 749 task executions over 28 keys

| task key | tasks | total ms | share |
| --- | --- | --- | --- |
| `Compile / compile / compileOptions` | 82 | 67,996 | 89 % |
| `Compile / compileIncremental` | 82 | 2,585 | 3 % |
| `Compile / compile / compileInputs2` | 81 | 1,972 | 3 % |
| `Compile / exportedProducts` | 81 | 1,902 | 2 % |
| `Compile / managedSources` | 81 | 1,336 | 2 % |
| `update` | 82 | 493 | 1 % |
| `Compile / scalacOptions` | 82 | 142 | 0 % |
| `Compile / managedClasspath` | 38 | 55 | 0 % |
| `Compile / unmanagedJars` | 22 | 34 | 0 % |
| `Compile / compileIncSetup` | 13 | 27 | 0 % |
| _remaining 18 keys_ | — | 145 | 0 % |

**edit leaf (`app`)** — wall 68.4 s, task time 116.8 s, 697 task executions over 21 keys

| task key | tasks | total ms | share |
| --- | --- | --- | --- |
| `Compile / compile / compileOptions` | 82 | 73,644 | 63 % |
| `Compile / compileIncremental` | 82 | 37,257 | 32 % |
| `Compile / compile / compileInputs2` | 82 | 1,996 | 2 % |
| `Compile / exportedProducts` | 81 | 1,935 | 2 % |
| `Compile / managedSources` | 81 | 1,156 | 1 % |
| `update` | 82 | 445 | 0 % |
| `Compile / scalacOptions` | 82 | 147 | 0 % |
| `Compile / managedClasspath` | 51 | 51 | 0 % |
| `Compile / compileIncSetup` | 14 | 34 | 0 % |
| `Compile / unmanagedJars` | 21 | 31 | 0 % |
| _remaining 11 keys_ | — | 68 | 0 % |

**edit deep dep (`m1`)** — wall 69.8 s, task time 104.3 s, 734 task executions over 27 keys

| task key | tasks | total ms | share |
| --- | --- | --- | --- |
| `Compile / compile / compileOptions` | 82 | 50,959 | 49 % |
| `Compile / compileIncremental` | 82 | 47,153 | 45 % |
| `Compile / compile / compileInputs2` | 81 | 2,042 | 2 % |
| `Compile / exportedProducts` | 81 | 1,918 | 2 % |
| `Compile / managedSources` | 81 | 1,342 | 1 % |
| `update` | 82 | 451 | 0 % |
| `Compile / scalacOptions` | 82 | 130 | 0 % |
| `Compile / externalDependencyClasspath` | 21 | 91 | 0 % |
| `Compile / managedClasspath` | 58 | 58 | 0 % |
| `Compile / unmanagedJars` | 19 | 36 | 0 % |
| _remaining 17 keys_ | — | 159 | 0 % |

Same two tasks, ~5× the cost: `compileOptions` goes from ~13,900 ms to 67,996 ms for identical work. Note it
is *cheaper* in the deep-edit cell (50,959 ms) than in the no-op — the deep edit recompiles `m1`, replacing
its symlinked class files with real ones, so the 27 modules that walk `m1/classes` stop paying the surcharge
for it. The mechanism shows up even in its own measurement noise.

### `exportJars := true`, real files

**no-op** — wall 5.3 s, task time 15.3 s, 821 task executions over 25 keys

| task key | tasks | total ms | share |
| --- | --- | --- | --- |
| `Compile / packageBin / packageConfiguration` | 81 | 8,961 | 59 % |
| `Compile / packageBin / mappings` | 81 | 2,188 | 14 % |
| `Compile / compile / compileOptions` | 81 | 1,016 | 7 % |
| `Compile / managedSources` | 81 | 1,005 | 7 % |
| `Compile / compile / compileInputs2` | 81 | 983 | 6 % |
| `update` | 82 | 370 | 2 % |
| `Compile / compileIncremental` | 81 | 302 | 2 % |
| `Compile / packageBin` | 81 | 162 | 1 % |
| `Compile / scalacOptions` | 82 | 131 | 1 % |
| `Compile / unmanagedJars` | 27 | 27 | 0 % |
| _remaining 15 keys_ | — | 111 | 1 % |

**edit leaf (`app`)** — wall 6.2 s, task time 15.7 s, 829 task executions over 24 keys

| task key | tasks | total ms | share |
| --- | --- | --- | --- |
| `Compile / packageBin / packageConfiguration` | 81 | 8,664 | 55 % |
| `Compile / packageBin / mappings` | 81 | 2,013 | 13 % |
| `Compile / compileIncremental` | 82 | 1,386 | 9 % |
| `Compile / managedSources` | 81 | 1,057 | 7 % |
| `Compile / compile / compileOptions` | 81 | 978 | 6 % |
| `Compile / compile / compileInputs2` | 81 | 850 | 5 % |
| _remaining 18 keys_ | — | 775 | 5 % |

**edit deep dep (`m1`)** — wall 13.3 s, task time 23.1 s, 811 task executions over 24 keys

| task key | tasks | total ms | share |
| --- | --- | --- | --- |
| `Compile / compileIncremental` | 82 | 9,165 | 40 % |
| `Compile / packageBin / packageConfiguration` | 81 | 8,182 | 35 % |
| `Compile / packageBin / mappings` | 81 | 1,945 | 8 % |
| `Compile / compile / compileOptions` | 81 | 1,006 | 4 % |
| `Compile / managedSources` | 81 | 973 | 4 % |
| `Compile / compile / compileInputs2` | 81 | 806 | 3 % |
| `Compile / packageBin` | 81 | 407 | 2 % |
| `update` | 82 | 368 | 2 % |
| `Compile / scalacOptions` | 82 | 151 | 1 % |
| `Compile / managedClasspath` | 27 | 27 | 0 % |
| _remaining 14 keys_ | — | 73 | 0 % |

This is the clearest single comparison in the report. Exporting jars takes `compileOptions` from
**13,988 ms to 1,016 ms** — 14× — because its classpath is now 81 jars, whose hashes are memoised on
`(lastModified, size, fileKey)`, instead of 81 directories to walk. What replaces it is packaging
(`packageConfiguration` + `mappings` = 11,149 ms), which is slightly *cheaper* than the walking it displaces,
and being per-module and independent it parallelises better — hence wall time drops further than task time.

### `exportJars := true`, cache-restored tree

**no-op** — wall 12.9 s, task time 38.0 s, 916 task executions over 29 keys

| task key | tasks | total ms | share |
| --- | --- | --- | --- |
| `Compile / packageBin / packageConfiguration` | 81 | 17,056 | 45 % |
| `Compile / compile / compileOptions` | 82 | 13,122 | 35 % |
| `Compile / packageBin / mappings` | 81 | 2,793 | 7 % |
| `Compile / compile / compileInputs2` | 81 | 1,639 | 4 % |
| `Compile / managedSources` | 81 | 1,316 | 3 % |
| `Compile / unmanagedJars` | 58 | 515 | 1 % |
| `Compile / compileIncremental` | 82 | 493 | 1 % |
| `update` | 82 | 365 | 1 % |
| `Compile / packageBin` | 81 | 256 | 1 % |
| `Compile / scalacOptions` | 82 | 146 | 0 % |
| _remaining 19 keys_ | — | 306 | 1 % |

**edit leaf (`app`)** — wall 14.4 s, task time 39.9 s, 867 task executions over 26 keys

| task key | tasks | total ms | share |
| --- | --- | --- | --- |
| `Compile / packageBin / packageConfiguration` | 81 | 17,686 | 44 % |
| `Compile / compile / compileOptions` | 82 | 13,642 | 34 % |
| `Compile / packageBin / mappings` | 81 | 2,798 | 7 % |
| `Compile / compileIncremental` | 82 | 1,754 | 4 % |
| `Compile / compile / compileInputs2` | 81 | 1,598 | 4 % |
| `Compile / managedSources` | 81 | 1,345 | 3 % |
| `update` | 82 | 407 | 1 % |
| `Compile / packageBin` | 81 | 290 | 1 % |
| `Compile / scalacOptions` | 82 | 133 | 0 % |
| `Compile / exportedProducts` | 5 | 47 | 0 % |
| _remaining 16 keys_ | — | 152 | 0 % |

**edit deep dep (`m1`)** — wall 21.9 s, task time 49.9 s, 897 task executions over 30 keys

| task key | tasks | total ms | share |
| --- | --- | --- | --- |
| `Compile / compile / compileOptions` | 82 | 15,543 | 31 % |
| `Compile / packageBin / packageConfiguration` | 81 | 14,839 | 30 % |
| `Compile / compileIncremental` | 82 | 12,736 | 26 % |
| `Compile / packageBin / mappings` | 81 | 2,753 | 6 % |
| `Compile / compile / compileInputs2` | 81 | 1,653 | 3 % |
| `Compile / managedSources` | 81 | 1,108 | 2 % |
| `Compile / packageBin` | 81 | 476 | 1 % |
| `update` | 82 | 458 | 1 % |
| `Compile / scalacOptions` | 82 | 134 | 0 % |
| `Compile / unmanagedJars` | 39 | 45 | 0 % |
| _remaining 20 keys_ | — | 194 | 0 % |

Jars keep directories off the *dependency* classpath but not out of the build: `packageConfiguration` must
enumerate each class directory to build its jar mappings, and `compileOptions` still walks each module's own
`backendOutput` (13,122 ms even here). Those two are what remain.

---

## 4. Mechanism 1 — every class directory is converted once per dependent, per run

`compile / compileOptions` (`Defaults.scala:2451`) and `compileJava / compileOptions` (`:989`) each map the
whole classpath through the converter:

```scala
val cp1 = backendOutput.value +: data(cp0)
val cp = cp1.map(converter.toPath).map(converter.toVirtualFile)
```

For a class directory, `toVirtualFile` dispatches to `MappedFileConverter.toDirectory`, which recursively
walks the tree, sorts it, and allocates a `MappedVirtualFile` per file — at construction, whether or not
anyone reads the hash it exists to provide. Both tasks are `Def.uncached`, so this happens on every
invocation, once per dependent, at two sites per project.

Counted directly by wrapping `fileConverter` and logging every conversion during **one no-op compile**:

| | |
| --- | --- |
| conversions in the run | 17,540 |
| jar/zip conversions | 9,675, ~0 ms total |
| directory conversions | 7,865 over 3,325 distinct paths, 15,243 ms |
| of which `*/classes` | **1,379 conversions over 82 distinct directories** |
| worst single directory | `m2/classes` converted **29 times**, 341 ms |

82 directories, 1,379 conversions: every class directory is walked ~17 times on average, a chain root 29
times, for a build that compiles nothing. That ratio is only possible if each dependent re-converts the same
directory — which is exactly what the two `compileOptions` sites do.

The entry being re-converted is **already** a converted `VirtualFile`: `exportedProducts` built it with
`converter.toVirtualFile(...)` (`ClasspathImpl.scala:112`), and every classpath task is `Def.uncached`, so
those instances reach dependents intact rather than being flattened to id+hash. The round-trip through
`toPath` discards the instance and rebuilds an identical one.

Nothing in the compile path reads a derived value from these objects — `Locate.definesClass`
(`Locate.scala:83`) takes `toPath` and re-reads the filesystem; library and product stamps go through
`Stamper.forHashInRootPaths` → `FarmHash.ofPath`; `MiniOptions.classpathHash` is the constant
`FileHash.of(file, 42)` for a directory (`ClasspathCache`); `CompileOptions` has no hash field. The
cached-compile key does not use these copies either — `compileInputs2` reads `data(cp0)` directly.

## 5. Mechanism 2 — cached outputs are symlinks, and walking symlinks costs 5×

`DiskActionCacheStore` materialises restored blobs as links rather than copies:

```scala
// util-cache/src/main/scala/sbt/util/ActionCacheStore.scala:324
if symlinkSupported.get() && Files.exists(casFile) then
  try Files.createSymbolicLink(outPath, casFile)
```

So after any cache restore, `target/**/classes/**/*.class` are symlinks into the CAS. In `scale/` after
`clean` plus one restoring compile: 162,003 of 162,003 files. In the private workspace these dimensions were
taken from, a partially rebuilt tree ran at 63,174 of 163,372 (39 %).

Walking such a tree is fundamentally more expensive. swoval's `SimpleFileTreeView.Lister` must call
`getSymbolicLinkTargetKind` for a symlinked entry — an extra `readAttributes` per file — and the target lives
in a different, very large directory (943,962 blobs), so locality is poor.

The whole-build effect, from §2 and §3 — same 162,003 files, same paths, same bytes, nothing recompiled in
either state:

| | no-op wall | `compileOptions` task time |
| --- | --- | --- |
| real files, as written by compilation | 7.35 / 7.15 / 7.14 s | 13,988 ms |
| restored from the action cache (symlinks) | 39.47 / 35.79 / 36.77 s | 67,996 ms |

The only difference between those two rows is whether the output files are regular files or symlinks into the
CAS. A second, independent confirmation falls out of §3: on the restored tree, `compileOptions` is *cheaper*
in the deep-edit cell (50,959 ms) than in the no-op (67,996 ms), because recompiling `m1` replaces its
symlinked class files with real ones and the 27 modules that walk `m1/classes` stop paying the surcharge for
that one directory.

The perverse consequence: **the better the cache hit rate, the slower every subsequent build**, until real
compiles gradually replace those files. A developer who compiled locally has a fast tree; a fresh clone, a CI
runner, or anyone who just ran `clean` has a slow one.

## 6. Mechanism 3 — an invalidated module re-packages its whole output even when nothing recompiles

`compileInputs2` puts the classpath refs — including each upstream class directory's content hash — into the
compile cache key. Editing one method body in `m1` therefore changes the key of all 26 downstream modules and
`app`: legitimate cache misses, even though zinc recompiles none of them. On a miss, `ActionCache.cache` runs
`organicTask` (`ActionCache.scala:97`) and afterwards unconditionally stores the declared outputs:

```scala
store.put(UpdateActionResultRequest(inputDigest, newOutputs, exitCode = 0)) match
  case Right(cachedResult) =>
    store.syncBlobs(cachedResult.outputFiles, outputDirectory)
```

`cachedCompileIncrementalTask` declares its entire output tree via `Def.declareOutputDirectory(vfDir)`. So
each of those 27 modules re-zips its class directory and writes it to the CAS **after zinc has decided there
is nothing to recompile** — ~2,000 files each, for a one-line change in a module they depend on.

The cost of that, across all four configurations (`compileIncremental`, deep edit vs no-op):

| configuration | no-op | deep edit | ratio |
| --- | --- | --- | --- |
| real files, `exportJars=false` | 848 ms | 16,049 ms | 19× |
| real files, `exportJars=true` | 302 ms | 9,165 ms | 30× |
| cache-restored, `exportJars=false` | 2,585 ms | 47,153 ms | 18× |
| cache-restored, `exportJars=true` | 493 ms | 12,736 ms | 26× |

Exporting jars roughly halves it (16,049 → 9,165 ms on real files; 47,153 → 12,736 ms on a restored tree).
The store path is file I/O — zip, write, link — not compilation: `ActionCache.packageDirectory` runs through
`IO.withTemporaryDirectory` and `ParallelGzipOutputStream` before `syncBlobs` materialises the result.

The information needed to skip it is already at the call site: `cachedCompileIncrementalTask` computes
`analysisResult.hasModified()`. When that is false the outputs are byte-identical to what the CAS already
holds, so re-packing is provably redundant.

---

## 7. What this means

- **The dominant cost of a no-op build is classpath directory conversion**, and it is redundant: 1,379
  conversions of 82 directories in a build that compiles nothing, rebuilding objects the classpath already
  carries, whose derived values no consumer reads. 76 % of task time on a real-files tree, 89 % on a restored
  one.
- **The dominant cost of an edit build is action-cache re-packaging** of modules that did not recompile —
  19–30× the no-op figure for a change that recompiles one module of 82.
- **Both are multiplied ~5× by the action cache's own restore strategy**, because symlinked trees are far more
  expensive to walk. The cache makes later builds slower, which is the opposite of its purpose.
- **`exportJars := true` is the most effective change available without patching sbt**, and it wins in all
  six scenarios — 22–45 % faster on real files, 2.8–3.7× on a restored tree. It does not remove directory
  walking (packaging enumerates the class directory, and `compileOptions` still walks each module's own
  output), so it is a mitigation rather than a fix, but it is a large one: a cache-restored tree with jars
  costs about what a freshly compiled tree with directories does.

### Directions worth considering

- **Reuse the classpath's own `VirtualFile` instances in `compileOptions`** instead of round-tripping through
  `toPath` → `toVirtualFile`. The instances already exist, and nothing in the compile path reads what the
  round-trip rebuilds (§4). This removes the duplication — 1,379 conversions down to 82.
- **Publish the producer's already-computed digest.** `cachedCompileIncrementalTask` returns
  `packedBackendOutput`, the CAS digest of the packed output directory, computed by the task that wrote the
  bytes. If `exportedProducts` published `HashedVirtualFileRef.of(dirId, packedDigest, size)` instead of a
  listing-backed `MappedDirectory`, no class directory would need walking at all — symlinked or not. The id
  stays the same, so the compiler classpath and `definesClass` are unaffected.
- **Skip the re-package when nothing changed.** `analysisResult.hasModified()` is already computed at the
  store site; when it is false the outputs are byte-identical to what the CAS holds (§6).
- **Or make the walk itself cheaper**, if it must stay: the listing needs each entry's name and whether it is
  a regular file, not the target kind of every symlink — which is what makes a restored tree expensive (§5).
