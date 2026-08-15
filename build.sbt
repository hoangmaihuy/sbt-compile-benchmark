// Reproduction for sbt/sbt — `contentHashStr` on a directory VirtualFile walks the whole tree and returns a
// constant, and is not memoised. See ISSUE.md. Public sbt 2.0.2, no plugins, no private repositories.
//
//   sbt "app/mechanism"       the two claims: cost is O(tree), result is a constant
//   sbt "app/cachedTaskCost"  the user-visible symptom, isolated to one cached-task input
//   sbt "realistic/symptom"   the realistic trigger: exportJars := false puts a class DIRECTORY on the classpath
//
// Scale with -Drepro.files=<n> (default 50000).

lazy val treeFileCount = settingKey[Int]("files in the synthetic tree (-Drepro.files)")
lazy val treeDir = settingKey[File]("the synthetic tree")
lazy val makeTree = taskKey[Unit]("Create the synthetic tree")

lazy val mechanism = taskKey[Unit]("Claim 1: cost is O(tree) and unmemoised. Claim 2: the hash is a constant.")

lazy val hashedDirRef = taskKey[xsbti.HashedVirtualFileRef]("UNCACHED: hashed ref to the tree")
lazy val plainDirRef = taskKey[xsbti.VirtualFileRef]("UNCACHED: plain (unhashed) ref to the same tree")
lazy val hashedFileRef = taskKey[xsbti.HashedVirtualFileRef]("UNCACHED: hashed ref to one file (control)")
lazy val consumeHashedDir = taskKey[Int]("CACHED: sole input is a hashed DIRECTORY ref")
lazy val consumePlainDir = taskKey[Int]("CACHED: sole input is a plain VirtualFileRef of the same directory")
lazy val consumeFile = taskKey[Int]("CACHED: sole input is a hashed FILE ref (control)")
lazy val cachedTaskCost = taskKey[Unit]("Run both cached tasks twice in-process and report per-run cost")

lazy val memoSoundness =
  taskKey[Unit]("Would a (lastModified, size, fileKey) memo on a DIRECTORY be sound? And does an instance cache?")

lazy val app = project
  .in(file("app"))
  .settings(
    treeFileCount := sys.props.get("repro.files").flatMap(_.toIntOption).getOrElse(50000),
    treeDir := target.value / "tree",
    makeTree := Def.uncached {
      val dir = treeDir.value
      val n = treeFileCount.value
      if ((dir ** "*").get().count(_.isFile) != n) {
        IO.delete(dir)
        (1 to n).foreach { i =>
          val sub = dir / s"p${i % 200}" / s"q${i % 20}"
          IO.createDirectory(sub)
          IO.write(sub / s"f$i.txt", s"content $i\n")
        }
      }
      streams.value.log.info(s"tree: $n files under $dir")
    },

    mechanism := Def.uncached {
      val conv = fileConverter.value
      val log = streams.value.log
      val dir = treeDir.value
      val one = dir / "p1" / "q1" / "f1.txt"
      def ms(f: => Any): Long = {
        val t0 = System.nanoTime(); val _ = f; (System.nanoTime() - t0) / 1000000L
      }
      val n = (dir ** "*").get().count(_.isFile)

      log.info(s"ref class for a directory: ${conv.toVirtualFile(dir.toPath).getClass.getName}")

      // CLAIM 1 — the cost is in contentHashStr, it is O(tree), and repeat calls do not get cheaper
      // (CacheImplicits memoises regular files on (lastModified, size, fileKey) but sends directories to
      // the un-memoised fallback).
      log.info(s"CLAIM1 dir($n files)  construct=${ms(conv.toVirtualFile(dir.toPath))}ms" +
        s" contentHashStr=${ms(conv.toVirtualFile(dir.toPath).contentHashStr)}ms" +
        s" again=${ms(conv.toVirtualFile(dir.toPath).contentHashStr)}ms" +
        s" sizeBytes=${ms(conv.toVirtualFile(dir.toPath).sizeBytes)}ms")
      log.info(s"CLAIM1 file(control)  contentHashStr=${ms(conv.toVirtualFile(one.toPath).contentHashStr)}ms" +
        s" again=${ms(conv.toVirtualFile(one.toPath).contentHashStr)}ms")

      // CLAIM 2 — and after all that work the value is the same constant for every directory, so it carries
      // no information about the contents at all.
      val probe = target.value / "claim2"
      IO.delete(probe)
      val a = probe / "a"; val b = probe / "b"; val empty = probe / "empty"
      IO.createDirectory(empty)
      (1 to 10).foreach(i => IO.write(a / s"f$i.txt", s"a$i"))
      (1 to 20).foreach(i => IO.write(b / s"f$i.txt", s"b$i"))
      Seq("tree" -> dir, "a(10 files)" -> a, "b(20 files)" -> b, "empty" -> empty).foreach { case (label, d) =>
        val vf = conv.toVirtualFile(d.toPath)
        log.info(f"CLAIM2 $label%-12s contentHashStr=${vf.contentHashStr} sizeBytes=${vf.sizeBytes}")
      }
    },

    hashedDirRef := Def.uncached {
      fileConverter.value.toVirtualFile(treeDir.value.toPath): xsbti.HashedVirtualFileRef
    },
    hashedFileRef := Def.uncached {
      fileConverter.value.toVirtualFile((treeDir.value / "p1" / "q1" / "f1.txt").toPath): xsbti.HashedVirtualFileRef
    },
    plainDirRef := Def.uncached {
      fileConverter.value.toVirtualFile(treeDir.value.toPath): xsbti.VirtualFileRef
    },
    consumeHashedDir := { val _ = hashedDirRef.value; 1 },
    consumePlainDir := { val _ = plainDirRef.value; 1 },
    consumeFile := { val _ = hashedFileRef.value; 1 },

    // sbt memoises a FILE's content hash on (lastModified, size, fileKey). If the same memo key were applied
    // to a DIRECTORY, would it ever go stale? A nested file's content can change without the directory's own
    // attributes changing at all.
    memoSoundness := Def.uncached {
      import java.nio.file.Files
      import java.nio.file.attribute.BasicFileAttributes
      val conv = fileConverter.value
      val log = streams.value.log
      val d = target.value / "memo"
      IO.delete(d)
      val nested = d / "sub" / "deep.txt"
      IO.write(nested, "AAAAA")
      def attrsOf(f: File) = Files.readAttributes(f.toPath, classOf[BasicFileAttributes])
      def memoKey(f: File) = {
        val a = attrsOf(f)
        (a.lastModifiedTime.toMillis, a.size, Option(a.fileKey).map(_.toString))
      }

      val keyBefore = memoKey(d)
      val instance = conv.toVirtualFile(d.toPath)
      val hashBefore = instance.contentHashStr

      Thread.sleep(1100) // well past filesystem mtime granularity
      IO.write(nested, "BBBBB") // same length; the point is the DIRECTORY's attributes

      val keyAfter = memoKey(d)
      val sameInstanceHash = instance.contentHashStr
      val freshInstanceHash = conv.toVirtualFile(d.toPath).contentHashStr

      log.info(s"MEMO dir attrs unchanged by a nested edit? ${keyBefore == keyAfter}")
      log.info(s"MEMO   before=$keyBefore")
      log.info(s"MEMO   after =$keyAfter")
      log.info(s"MEMO same instance re-reports the old hash? ${sameInstanceHash == hashBefore}")
      log.info(s"MEMO fresh instance sees the change?        ${freshInstanceHash != hashBefore}")
      log.info(
        if (keyBefore == keyAfter && freshInstanceHash != hashBefore)
          "MEMO => UNSOUND: that memo key is unchanged while the correct hash changed."
        else "MEMO => that memo key would have detected this change."
      )
    },

    cachedTaskCost := Def.uncached {
      val log = streams.value.log
      log.info("Run these and compare wall time; both are cache hits after the first run:")
      log.info("  sbt \"app/consumeHashedDir\"   <- pays the tree walk on EVERY invocation")
      log.info("  sbt \"app/consumeFile\"        <- constant (control)")
    }
  )

// ── Cost proportional to a project's OWN output ──────────────────────────────────────────────────
// Two projects with NO dependencies and no dependents, so the only classpath directory in play is the
// project's own output. A no-op compile of each still costs in proportion to how many files that output
// contains, because `exportedProducts` converts the products directory on every run and that conversion
// lists the whole tree. See ISSUE-exported-products.md.

def solo(id: String, sourceCount: Int): Project =
  Project(id, file(id))
    .settings(
      Compile / sourceGenerators += Def.task {
        val dir = (Compile / sourceManaged).value / "gen"
        val generated: Seq[File] = (1 to sourceCount).map { i =>
          val f = dir / s"S$i.scala"
          IO.write(f, s"package solo\nclass S$i { def v: Int = $i }\n")
          f
        }
        generated
      }.taskValue
    )

lazy val soloSmall = solo("soloSmall", 50)
lazy val soloBig = solo("soloBig", 4000)

// ── The realistic trigger ────────────────────────────────────────────────────────────────────────
// `exportJars := false` (the sbt 1.x default, still common in sbt 2 builds) makes an internal dependency
// reach the classpath as a class DIRECTORY instead of a jar. Every cached task that reads that classpath then
// pays the walk above, per directory, per invocation. Flip -Drepro.exportJars=true to compare.

ThisBuild / exportJars := sys.props.get("repro.exportJars").contains("true")

lazy val bigClasspath = settingKey[Boolean]("add the big pre-built tree to realistic's classpath (-Drepro.bigcp)")
ThisBuild / bigClasspath := sys.props.get("repro.bigcp").contains("true")

lazy val generatedSources = settingKey[Int]("sources generated in `upstream` (-Drepro.sources)")
lazy val symptom = taskKey[Int]("CACHED: sole input is Compile/fullClasspath, which contains upstream's output")

lazy val upstream = project
  .in(file("upstream"))
  .settings(
    generatedSources := sys.props.get("repro.sources").flatMap(_.toIntOption).getOrElse(5000),
    Compile / sourceGenerators += Def.task {
      val dir = (Compile / sourceManaged).value / "gen"
      IO.createDirectory(dir)
      val generated: Seq[File] = (1 to generatedSources.value).map { i =>
        val f = dir / s"C$i.scala"
        IO.write(f, s"package gen\nclass C$i { def v: Int = $i }\n")
        f
      }
      generated
    }.taskValue
  )

// Is the round-trip in `compileOptions` (Defaults.scala:2514, `cp.map(c.toPath).map(c.toVirtualFile)`)
// re-doing work the classpath entry has already done? Report, per entry, whether the ref the classpath
// carries is *already* a VirtualFile, and what a fresh conversion of the same path costs.
lazy val proveReuse = taskKey[Unit]("classpath entries: already VirtualFile? cost of re-converting them?")
lazy val dirCostSplit = taskKey[Unit]("split a directory conversion into listing vs content hashing")

// What the cached-compile key costs: `compileInputs2` serialises the classpath through
// `hashedVirtualFileRefToStr` (CacheImplicits:107 -> HashedVirtualFileRefFormats:14), which for a
// directory falls through the file memo and reads `contentHashStr`.
lazy val keyCost = taskKey[Unit]("cost of serialising each classpath entry the way the compile key does")

lazy val realistic = project
  .in(file("realistic"))
  .dependsOn(upstream)
  .settings(
    proveReuse := Def.uncached {
      val c = fileConverter.value
      val log = streams.value.log
      def ms(f: => Any): Long = {
        val t0 = System.nanoTime(); val _ = f; (System.nanoTime() - t0) / 1000000L
      }
      val entries = (Compile / dependencyClasspath).value.map(_.data)
      val dirs = entries.filter(r => java.nio.file.Files.isDirectory(c.toPath(r)))
      log.info(s"REUSE ${entries.size} classpath entries, ${dirs.size} of them directories")
      dirs.foreach { ref =>
        val alreadyVF = ref.isInstanceOf[xsbti.VirtualFile]
        val p = c.toPath(ref)
        val files = (p.toFile ** "*").get().count(_.isFile)
        log.info(
          f"REUSE ${p.getFileName}%-12s files=$files%-7d alreadyVirtualFile=$alreadyVF%-5s" +
            s" reConvert=${ms(c.toVirtualFile(p))}ms reConvertAgain=${ms(c.toVirtualFile(p))}ms"
        )
      }
    },

    dirCostSplit := Def.uncached {
      val c = fileConverter.value
      val log = streams.value.log
      def ms(f: => Any): Long = {
        val t0 = System.nanoTime(); val _ = f; (System.nanoTime() - t0) / 1000000L
      }
      val dirs = (Compile / dependencyClasspath).value.map(_.data)
        .map(c.toPath)
        .filter(java.nio.file.Files.isDirectory(_))
      dirs.foreach { p =>
        var vf: xsbti.VirtualFile = null
        val construct = ms { vf = c.toVirtualFile(p) }
        val hash = ms(vf.contentHashStr)
        val hashAgain = ms(vf.contentHashStr)
        log.info(f"SPLIT ${p.getFileName}%-12s listing=${construct}%5dms hash=${hash}%5dms" +
          f" hashAgain=${hashAgain}%5dms")
      }
    },

    keyCost := Def.uncached {
      val c = fileConverter.value
      val log = streams.value.log
      def ms(f: => Any): Long = {
        val t0 = System.nanoTime(); val _ = f; (System.nanoTime() - t0) / 1000000L
      }
      val entries = (Compile / dependencyClasspath).value.map(_.data)
      entries.foreach { ref =>
        val p = c.toPath(ref)
        val isDir = java.nio.file.Files.isDirectory(p)
        val first = ms(s"${ref.id}>${ref.contentHashStr}/${ref.sizeBytes}")
        val again = ms(s"${ref.id}>${ref.contentHashStr}/${ref.sizeBytes}")
        log.info(f"KEY ${p.getFileName}%-22s dir=$isDir%-5s ${ref.getClass.getSimpleName}%-20s" +
          f" keyStr=${first}%5dms again=${again}%5dms")
      }
    },

    symptom := {
      val cp = (Compile / fullClasspath).value
      cp.size
    },
    // Put the big pre-built tree on the classpath as a DIRECTORY, without paying to compile 50,000 sources.
    // `-Drepro.bigcp=true` adds it; the delta against the default is the per-compile directory-walk cost.
    // NB: the flag is read into a SETTING (evaluated at load). Reading `sys.props` inside the task body
    // instead reads the running server's properties, so a -D on the client is silently ignored.
    Compile / unmanagedClasspath ++= {
      if (!bigClasspath.value) Nil
      else {
        val conv = fileConverter.value
        Seq(Attributed.blank(conv.toVirtualFile((app / treeDir).value.toPath): xsbti.HashedVirtualFileRef))
      }
    }
  )
