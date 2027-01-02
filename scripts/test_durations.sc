#!/usr/bin/env -S scala-cli shebang -S 3
//
// Take the output of `sbt test`, pipe it through this command to find the longest running tests.
//
// ```bash
// sbt test | tee test_output.log
// scripts/test_durations.sc 10 < test_output.log
// ```
//
// The optional limit defaults to 10.
//

// What this script does:
// - Remove escape codes.
// - Keep lines that start with a `+`, these are either suites or tests.
// - Iterate through the lines, keep lines that end with a duration (e.g. "10 s 321 ms")
//   together will their preceding suite lines that were indented less (called parents here).
// - Order lines by duration (longest first), keep the first [limit].
// - Print the lines, prepending the suite lines.

import scala.io.Source

val limit = args.headOption.map(_.toInt).getOrElse(10)

val escapeCodes = """(?:\x1B\[[0-?]*[ -/]*[@-~]|\x1B\].*?(?:\x07|\x1B\\)|\x1B[PX^_].*?\x1B\\|\x1B[ -/]*[0-~])""".r
val treeLinePattern = """^( *)\+.*$""".r
val durationPattern = """(?:(\d+) s )?(\d+) ms$""".r

case class Row(line: String, indentation: Int, duration: Option[Long], parent: Option[Row])

val rows = Source.stdin.getLines().foldLeft((Vector.empty[Row], List.empty[Row])) {
  case ((rows, ancestors), rawLine) =>
    val line = escapeCodes.replaceAllIn(rawLine, "")

    treeLinePattern.findFirstMatchIn(line) match {
      case Some(matched) =>
        val indentation = matched.group(1).length
        val remainingAncestors = ancestors.dropWhile(_.indentation >= indentation)
        val duration = durationPattern.findFirstMatchIn(line).map { durationMatch =>
          val seconds = Option(durationMatch.group(1)).map(_.toLong).getOrElse(0L)
          seconds * 1000 + durationMatch.group(2).toLong
        }
        val row = Row(line, indentation, duration, remainingAncestors.headOption)
        val updatedRows = duration match {
          case None => rows
          case Some(_) => rows :+ row
        }
        (updatedRows, row :: remainingAncestors)
      case None => (rows, ancestors)
    }
}._1

def prependParentLines(row: Row): Vector[Row] =
  row.parent.map(prependParentLines).getOrElse(Vector.empty) :+ row

// Stable sort: equal durations retain their input order.
rows.filter(_.duration.isDefined)
  .sortBy(row => -row.duration.get)
  .take(limit)
  .flatMap(prependParentLines)
  .foreach(row => println(row.line))
