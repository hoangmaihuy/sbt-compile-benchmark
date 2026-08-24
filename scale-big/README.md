# scale-big — the scale rig with realistic class-file sizes

Same build as [`../scale`](../scale): 81 modules as three chains of depth 27, `app` depending on the
three tips. The only difference is **how big the emitted class files are**.

`scale/` was sized to match a real workspace's *file count* (162,003 files), not its *file sizes*.
Its generated classes are 0.43 KiB with no variance, ~20x smaller than real Scala 3 output. That is
the right trade for the classpath-walk costs `scale/` was built to study, and the wrong one for
anything whose cost is proportional to bytes — compression, hashing, I/O volume. Measuring parallel
archive writing on `scale/` reports roughly nothing; the same measurement here reports -63%.

Sizes are lognormal (sigma 1.385) fitted to a real sbt 2 Scala 3 workspace of 111 JVM modules and
133,167 class/tasty files:

| | mean | median | p90 | p99 | deflate |
| --- | --- | --- | --- | --- | --- |
| real workspace | 9.21 KiB | 3.53 KiB | 19.55 KiB | 82.31 KiB | 3.19:1 |
| `scale-big` | 9.77 KiB | 3.72 KiB | 20.15 KiB | — | 3.09:1 |
| `scale` | 0.43 KiB | 0.41 KiB | 0.45 KiB | 0.45 KiB | — |

Each class carries string constants drawn from a 2200-word vocabulary. The vocabulary is sized so
the bytes deflate at ~3.1:1 like bytecode — repetitive filler would crush at high speed and
understate both the cost of archiving and any gain from changing it. Matching the mean alone is not
enough either: real output has a long tail (p99 is 9x the mean) that a uniform or mildly skewed
distribution does not reproduce.

642 entries and 6.1 MiB per module, 0.48 GiB in total.

## Running it

```bash
cd scale-big
../sbt "app/Compile/compile"                                  # first build
../sbt -Dscale.exportJars=true "app/Compile/compile"          # jars on the classpath
../sbt -Dscale.exportJars=true -Dscale.pipelining=true …      # and build pipelining
```

Restart the server (`../sbt shutdown`) after changing `sbt.version` or any `-D`: a running server
keeps the flags it started with, and a client-side `-D` silently does nothing.

Unlike `scale/`, sources are generated **once per clean** rather than on every build. At these sizes
regenerating a few hundred MB of source would dominate every no-op.

## Regenerating

`build.sbt` is generated. To change the shape or the size distribution:

```bash
tools/mkscalebig.py <sourcesPerModule> <classesPerSource> <payloadMedian> <vocabSize>
tools/mkscalebig.py 40 8 3400 2200        # the defaults that produced the table above
rm -rf target                             # sources are cached per clean
```

## A/B harness

`tools/pairtrace.sh` compares two locally published sbt versions on this rig. It exists because
wall clock alone cannot resolve a few-percent component:

- pairs the two versions **within** each repetition with the order alternating — whichever version
  runs second is otherwise consistently favoured
- gives every measurement its own fresh `-Dsbt.cacheversion`, so no measurement depends on what the
  session did before it
- waits for `project/target/active.json` to disappear after `shutdown` and asserts the server
  reports the expected version — the server socket is keyed by *directory*, not sbt version, so a
  measured command can otherwise land on the previous version's dying server
- requires a cold build to have compiled all 82 modules, discarding the attempt otherwise: an
  intermittent dotty unpickling crash truncates a cold build and would record as a *faster* time

```bash
tools/tracematrix.sh                                    # all three configs, 3 reps, paired
python3 tools/summarise.py local/parzip-trace-matrix.txt
```
