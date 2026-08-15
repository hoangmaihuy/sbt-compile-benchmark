// A scale model of a large multi-project build, sized to match a large private Scala workspace:
// 81 projects as 3 parallel chains of depth 27, each emitting ~2000 output files into a deep
// package tree (~162000 files in total). `app` depends on every chain tip, so its classpath carries all
// 81 class directories — the shape that makes classpath handling expensive.
//
//   sbt "app/Compile/compile"              first run builds everything; run it again for the measurement
//   sbt clean; sbt "app/Compile/compile"   restores outputs from the action cache AS SYMLINKS, which is
//                                          how a cached build actually looks on disk
//
// Keep the dependency graph path-count small: a layered graph where every project depends on a whole
// previous layer has exponentially many paths, and sbt's classpath computation does not finish.
// Restart the server (`sbt shutdown`) after changing sbt.version or -D flags.

val SourcesPerModule = 40
val ClassesPerSource = 25

ThisBuild / exportJars := sys.props.get("scale.exportJars").contains("true")
ThisBuild / scalaVersion := "3.8.4"

def mod(i: Int): Project =
  Project(s"m$i", file(s"m$i"))
    .settings(
      Compile / sourceGenerators += Def.task {
        val dir = (Compile / sourceManaged).value / "gen"
        val generated: Seq[File] = (1 to SourcesPerModule).map { s =>
          val f = dir / s"p$s" / s"S$s.scala"
          val classes = (1 to ClassesPerSource)
            .map(c => s"class C${s}_$c { def v: Int = $c }")
            .mkString("\n")
          IO.write(f, s"package com.example.repro.m$i.p$s\n$classes\n")
          f
        }
        generated
      }.taskValue
    )

lazy val m1 = mod(1)
lazy val m2 = mod(2).dependsOn(m1)
lazy val m3 = mod(3).dependsOn(m2)
lazy val m4 = mod(4).dependsOn(m3)
lazy val m5 = mod(5).dependsOn(m4)
lazy val m6 = mod(6).dependsOn(m5)
lazy val m7 = mod(7).dependsOn(m6)
lazy val m8 = mod(8).dependsOn(m7)
lazy val m9 = mod(9).dependsOn(m8)
lazy val m10 = mod(10).dependsOn(m9)
lazy val m11 = mod(11).dependsOn(m10)
lazy val m12 = mod(12).dependsOn(m11)
lazy val m13 = mod(13).dependsOn(m12)
lazy val m14 = mod(14).dependsOn(m13)
lazy val m15 = mod(15).dependsOn(m14)
lazy val m16 = mod(16).dependsOn(m15)
lazy val m17 = mod(17).dependsOn(m16)
lazy val m18 = mod(18).dependsOn(m17)
lazy val m19 = mod(19).dependsOn(m18)
lazy val m20 = mod(20).dependsOn(m19)
lazy val m21 = mod(21).dependsOn(m20)
lazy val m22 = mod(22).dependsOn(m21)
lazy val m23 = mod(23).dependsOn(m22)
lazy val m24 = mod(24).dependsOn(m23)
lazy val m25 = mod(25).dependsOn(m24)
lazy val m26 = mod(26).dependsOn(m25)
lazy val m27 = mod(27).dependsOn(m26)
lazy val m28 = mod(28)
lazy val m29 = mod(29).dependsOn(m28)
lazy val m30 = mod(30).dependsOn(m29)
lazy val m31 = mod(31).dependsOn(m30)
lazy val m32 = mod(32).dependsOn(m31)
lazy val m33 = mod(33).dependsOn(m32)
lazy val m34 = mod(34).dependsOn(m33)
lazy val m35 = mod(35).dependsOn(m34)
lazy val m36 = mod(36).dependsOn(m35)
lazy val m37 = mod(37).dependsOn(m36)
lazy val m38 = mod(38).dependsOn(m37)
lazy val m39 = mod(39).dependsOn(m38)
lazy val m40 = mod(40).dependsOn(m39)
lazy val m41 = mod(41).dependsOn(m40)
lazy val m42 = mod(42).dependsOn(m41)
lazy val m43 = mod(43).dependsOn(m42)
lazy val m44 = mod(44).dependsOn(m43)
lazy val m45 = mod(45).dependsOn(m44)
lazy val m46 = mod(46).dependsOn(m45)
lazy val m47 = mod(47).dependsOn(m46)
lazy val m48 = mod(48).dependsOn(m47)
lazy val m49 = mod(49).dependsOn(m48)
lazy val m50 = mod(50).dependsOn(m49)
lazy val m51 = mod(51).dependsOn(m50)
lazy val m52 = mod(52).dependsOn(m51)
lazy val m53 = mod(53).dependsOn(m52)
lazy val m54 = mod(54).dependsOn(m53)
lazy val m55 = mod(55)
lazy val m56 = mod(56).dependsOn(m55)
lazy val m57 = mod(57).dependsOn(m56)
lazy val m58 = mod(58).dependsOn(m57)
lazy val m59 = mod(59).dependsOn(m58)
lazy val m60 = mod(60).dependsOn(m59)
lazy val m61 = mod(61).dependsOn(m60)
lazy val m62 = mod(62).dependsOn(m61)
lazy val m63 = mod(63).dependsOn(m62)
lazy val m64 = mod(64).dependsOn(m63)
lazy val m65 = mod(65).dependsOn(m64)
lazy val m66 = mod(66).dependsOn(m65)
lazy val m67 = mod(67).dependsOn(m66)
lazy val m68 = mod(68).dependsOn(m67)
lazy val m69 = mod(69).dependsOn(m68)
lazy val m70 = mod(70).dependsOn(m69)
lazy val m71 = mod(71).dependsOn(m70)
lazy val m72 = mod(72).dependsOn(m71)
lazy val m73 = mod(73).dependsOn(m72)
lazy val m74 = mod(74).dependsOn(m73)
lazy val m75 = mod(75).dependsOn(m74)
lazy val m76 = mod(76).dependsOn(m75)
lazy val m77 = mod(77).dependsOn(m76)
lazy val m78 = mod(78).dependsOn(m77)
lazy val m79 = mod(79).dependsOn(m78)
lazy val m80 = mod(80).dependsOn(m79)
lazy val m81 = mod(81).dependsOn(m80)

lazy val app = Project("app", file("app"))
  .dependsOn(m27, m54, m81)
  .settings(
    Compile / sourceGenerators += Def.task {
      val f = (Compile / sourceManaged).value / "gen" / "App.scala"
      IO.write(f, "package app\nobject App { def v: Int = new com.example.repro.m1.p1.C1_1().v }\n")
      Seq(f)
    }.taskValue
  )
