import sbt.Def
import MimaSettings.mimaSettings
import org.typelevel.scalacoptions.ScalacOptions
import scala.sys.process.*
import scala.util.Try

/**
 * As of zio-kafka version 2.8.0 releases are binary compatible. This is checked with Mima.
 *
 * Keep this value set to the oldest minor release (with patch version set to "0") that is still binary compatible.
 *
 * Set this value to `None` when master is _not_ binary compatible with the latest minor release, the next release shall
 * increase the minor version.
 */
lazy val binCompatVersionToCompare =
  // Note, "git describe --tags"
  // either produces something like "v2.8.2-40-ge8a844a1" (not building from a release tag),
  // or "v2.8.2" (building from a release tag),
  Try("git describe --tags".!!).toOption
    .map(_.strip())
    // Only continue when we're building from a release tag
    .filter(_.matches("v[0-9]+\\.[0-9]+\\.[0-9]+"))
    // Do not continue when this is a new minor version (when patch version is set to "0")
    .filterNot(_.endsWith(".0"))
    .map { tag =>
      // Remove `v` and set patch version to `0`
      val compatVersion = tag.stripPrefix("v").split('.').take(2).mkString(".") + ".0"
      println(s"Mima check compares against version $compatVersion")
      compatVersion
    }

lazy val kafkaVersion         = "4.4.0"
lazy val embeddedKafkaVersion = "4.4.0.1" // Should be the same as kafkaVersion, except for the patch part

lazy val kafkaClients = "org.apache.kafka" % "kafka-clients"   % kafkaVersion
lazy val logback      = "ch.qos.logback"   % "logback-classic" % "1.6.10"

enablePlugins(ZioSbtEcosystemPlugin, ZioSbtCiPlugin)

lazy val _scala213 = "2.13.18"
lazy val _scala3   = "3.9.0"

inThisBuild(
  List(
    name         := "ZIO Kafka",
    zioVersion   := "2.1.28",
    scalaVersion := _scala213,
    // zio-sbt defines these 'scala213' and 'scala3' settings, but we need to define them here to override the defaults and better control them
    scala213 := _scala213,
    scala3   := _scala3,
    // We only support Scala 2.13+ and 3+. See https://github.com/zio/zio-kafka/releases/tag/v2.7.0
    crossScalaVersions       := List(scala213.value, scala3.value),
    ciEnabledBranches        := Seq("master", "series/0.x"),
    Test / parallelExecution := false,
    Test / fork              := true,
    run / fork               := true,
    ciJvmOptions ++= Seq("-Xms6G", "-Xmx6G", "-Xss4M", "-XX:+UseG1GC"),
    scalafixDependencies ++= List(
      "com.github.vovapolu"                      %% "scaluzzi" % "0.1.23",
      "io.github.ghostbuster91.scalafix-unified" %% "unified"  % "0.0.9"
    ),
    developers := List(
      Developer(
        "iravid",
        "Itamar Ravid",
        "iravid@iravid.com",
        url("https://github.com/iravid")
      ),
      Developer(
        "svroonland",
        "svroonland",
        "",
        url("https://github.com/svroonland")
      ),
      Developer(
        "guizmaii",
        "Jules Ivanic",
        "",
        url("https://github.com/guizmaii")
      ),
      Developer(
        "erikvanoosten",
        "Erik van Oosten",
        "",
        url("https://github.com/erikvanoosten")
      )
    )
  )
)

lazy val root = project
  .in(file("."))
  .settings(
    name           := "zio-kafka",
    publish / skip := true,
    crossScalaVersions := Nil, // https://www.scala-sbt.org/1.x/docs/Cross-Build.html#Cross+building+a+project+statefully,
    commands += lint
  )
  .aggregate(
    zioKafka,
    zioKafkaTestkit,
    zioKafkaTest,
    zioKafkaBench,
    zioKafkaExample,
    docs
  )

def stdSettings(prjName: String) = Seq(
  name              := s"$prjName",
  scalafmtOnCompile := !insideCI.value,
  tpolecatExcludeOptions ++= Set(ScalacOptions.lintInferAny, ScalacOptions.deprecation),
  tpolecatScalacOptions += ScalacOptions.warnOption("conf:cat=deprecation:s"),
  // Since Scala 3.4 the compiler warns about constructs that we cannot change while we still cross-compile
  // with Scala 2.13: `with` as a type operator, `_` as a wildcard type argument and alphanumeric methods
  // used infix. `&` and `?` do not exist in Scala 2.13, so those warnings are not actionable here and
  // -Werror turns them into build failures. Keep the language level at 3.3 until we drop Scala 2.13.
  scalacOptions ++= {
    CrossVersion.partialVersion(scalaVersion.value) match {
      case Some((3, _)) => Seq("-source:3.3")
      case _            => Seq.empty
    }
  },
  // workaround for bad constant pool issue
  (Compile / doc) := Def.taskDyn {
    val default = (Compile / doc).taskValue
    Def.task(default.value)
  }.value,
  libraryDependencies ++= {
    CrossVersion.partialVersion(scalaVersion.value) match {
      case Some((2, _)) => Seq(compilerPlugin("com.olegpy" %% "better-monadic-for" % "0.3.1"))
      case _            => List.empty
    }
  }
) ++ scalafixSettings

lazy val zioKafka =
  project
    .in(file("zio-kafka"))
    .enablePlugins(BuildInfoPlugin)
    .settings(stdSettings("zio-kafka"))
    .settings(buildInfoSettings("zio.kafka"))
    .settings(mimaSettings(binCompatVersionToCompare, failOnProblem = true))
    .settings(enableZIO(enableStreaming = true))
    .settings(
      libraryDependencies ++= Seq(kafkaClients)
    )

lazy val zioKafkaTestkit =
  project
    .in(file("zio-kafka-testkit"))
    .dependsOn(zioKafka)
    .enablePlugins(BuildInfoPlugin)
    .settings(stdSettings("zio-kafka-testkit"))
    .settings(mimaSettings(binCompatVersionToCompare, failOnProblem = false))
    .settings(
      libraryDependencies ++= Seq(
        "dev.zio"                 %% "zio"            % zioVersion.value,
        "dev.zio"                 %% "zio-test"       % zioVersion.value,
        "io.github.embeddedkafka" %% "embedded-kafka" % embeddedKafkaVersion,
        kafkaClients
      )
    )

lazy val zioKafkaTest =
  project
    .in(file("zio-kafka-test"))
    .dependsOn(zioKafka, zioKafkaTestkit)
    .enablePlugins(BuildInfoPlugin)
    .settings(stdSettings("zio-kafka-test"))
    .settings(buildInfoSettings("zio.kafka"))
    .settings(enableZIO(enableStreaming = true))
    .settings(publish / skip := true)
    .settings(
      libraryDependencies ++= Seq(
        kafkaClients,
        logback                    % Test,
        "dev.zio"                 %% "zio-logging-slf4j" % "2.5.5" % Test,
        "io.github.embeddedkafka" %% "embedded-kafka"    % embeddedKafkaVersion
      )
    )

lazy val zioKafkaBench =
  project
    .in(file("zio-kafka-bench"))
    .enablePlugins(JmhPlugin)
    .settings(stdSettings("zio-kafka-bench"))
    .settings(publish / skip := true)
    .settings(libraryDependencies += logback)
    .dependsOn(zioKafka, zioKafkaTestkit)

lazy val zioKafkaExample =
  project
    .in(file("zio-kafka-example"))
    .enablePlugins(JavaAppPackaging)
    // The `dependsOn` pulls in:
    //  "dev.zio" %% "zio-kafka"         % "version",
    //  "dev.zio" %% "zio-kafka-testkit" % "version" % Test,
    .dependsOn(zioKafka, zioKafkaTestkit % "test")
    .settings(stdSettings("zio-kafka-example"))
    .settings(publish / skip := true)
    .settings(run / fork := false)
    .settings(
      libraryDependencies ++= Seq(
        "dev.zio"                 %% "zio"                % zioVersion.value,
        "dev.zio"                 %% "zio-logging-slf4j2" % "2.5.5",
        "io.github.embeddedkafka" %% "embedded-kafka"     % embeddedKafkaVersion,
        logback,
        "dev.zio" %% "zio-test" % zioVersion.value % Test
      ),
      // Scala 3 compiling fails with:
      // [error] Modules were resolved with conflicting cross-version suffixes in ProjectRef(uri("file:/home/runner/work/zio-kafka/zio-kafka/"), "zioKafkaExample"):
      // [error]    org.scala-lang.modules:scala-collection-compat _3, _2.13
      // Prevent this error by excluding "scala-collection-compat" (see zio-kafka docs),
      // or by skipping scala 3 completely.
      crossScalaVersions -= scala3.value
    )

addCommandAlias("fmt", "all scalafmtSbt scalafmt test:scalafmt")
addCommandAlias("check", "all scalafmtSbtCheck scalafmtCheck test:scalafmtCheck")
addCommandAlias("mimaCheck", "+zioKafka/mimaReportBinaryIssues;+zioKafkaTestkit/mimaReportBinaryIssues")

lazy val docs = project
  .in(file("zio-kafka-docs"))
  .settings(
    moduleName := "zio-kafka-docs",
    // Reset scala options, warning are okay in the docs
    scalacOptions := Seq("--encoding", "utf8", "--feature"),
    projectName   := "ZIO Kafka",
    readmeBanner := {
      val logoBase = "https://raw.githubusercontent.com/zio/zio-kafka/master/brand"
      // <picture> lets GitHub swap the logo per theme: the light logo's wordmark is near-black,
      // which would be invisible on GitHub's dark canvas without the dark variant.
      s"""|
          |<picture>
          |  <source media="(prefers-color-scheme: dark)" srcset="$logoBase/zio-kafka-logo-dark.svg">
          |  <img alt="ZIO Kafka" src="$logoBase/zio-kafka-logo-light.svg" width="520">
          |</picture>
          |""".stripMargin
    },
    mainModuleName                             := (zioKafka / moduleName).value,
    projectStage                               := ProjectStage.ProductionReady,
    ScalaUnidoc / unidoc / unidocProjectFilter := inProjects(zioKafka),
    readmeCredits :=
      "This library is heavily inspired and made possible by the research and implementation done in " +
        "[Alpakka Kafka](https://github.com/akka/alpakka-kafka), a library maintained by the Akka team and originally " +
        "written as Reactive Kafka by SoftwareMill.",
    readmeLicense += s"\n\nCopyright 2021-${java.time.Year.now()} Itamar Ravid and the zio-kafka contributors.",
    libraryDependencies += "dev.zio" %% "zio-json"       % "1.1.3",
    libraryDependencies += "dev.zio" %% "zio-sbt-source" % "0.8.17" // mdoc:embed for example files
  )
  .enablePlugins(WebsitePlugin)
  .dependsOn(zioKafka, zioKafkaTestkit)

// Extend 'lint' with mimaCheck
lazy val lint = {
  val defaultLint = zio.sbt.Commands.ComposableCommand.lint
  defaultLint.copy(commandStrings = defaultLint.commandStrings :+ "mimaCheck").toCommand
}
