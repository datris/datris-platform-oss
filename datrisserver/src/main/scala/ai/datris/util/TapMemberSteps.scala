package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model.{DatrisException, TapConfig}

/** The per-tap step of the operations that change one field of many taps
  * (catalog rename and detach, the pipeline-rename repoint), over seams so
  * the routes' member handling is tested as the routes run it
  * (plans/stories/tap-definition-writes-serialised.md, Decision 3). The
  * routes pass the live reads and the locked write
  * ([[TapConfigIO.updateIfSame]]); everything here runs on the route's
  * thread, inside the catalog lock, one tap at a time. */
object TapMemberSteps {

    /** One tap member of a catalog rename or detach. `read` is the member
      * read the scope check is made on (it throws for a member already gone
      * or moved out of the catalog: today's `failed` entries); `check` the
      * scope check (throws to refuse); `write` the locked single-field write.
      * None: written. Some(`changed(n)`): the member changed after it was
      * checked and was left as it is (the route lists it under `failed`). */
    def moveMember[T](
        n: String,
        read: String => TapConfig,
        check: TapConfig => Unit,
        write: TapConfig => Either[String, T],
        changed: String => String
    ): Option[String] = {
        val live = read(n)
        check(live)
        write(live) match {
            case Left(_) => Some(changed(n))
            case Right(_) => None
        }
    }

    /** One tap of a pipeline rename's repoint. `read` is the live read (null:
      * the tap is gone, which throws: a `failed` entry); a tap no longer
      * targeting `oldPipeline` is not written; `write` is the locked
      * single-field write. True: re-pointed. False: the tap changed since the
      * route listed it (pointed elsewhere, handed over, or deleted and created
      * again) and was left as it is. Throws when the tap is gone. */
    def repointMember[T](n: String, oldPipeline: String, read: String => TapConfig, write: TapConfig => Either[String, T]): Boolean = {
        val live = read(n)
        if (live == null) throw new DatrisException("Tap " + n + " no longer exists")
        if (live.targetPipeline != oldPipeline) false
        else
            write(live) match {
                case Left("missing") => throw new DatrisException("Tap " + n + " no longer exists")
                case Left(_) => false
                case Right(_) => true
            }
    }

    /** What a pipeline rename reports about its taps. `moved`: re-pointed;
      * `visibleFailed`: failed taps the caller may see (listed by name);
      * `warnings`: a tap that changed meanwhile, by name when visible, and a
      * count of hidden failed or changed taps. */
    final case class RepointReport(moved: Seq[TapConfig], visibleFailed: Seq[(String, String)], warnings: Seq[String])

    /** Pure: the pipeline rename's tap report from the per-tap results. */
    def repointReport(
        toMove: Seq[TapConfig],
        result: CatalogOps.Result,
        changed: Set[String],
        visible: String => Boolean,
        newName: String
    ): RepointReport = {
        val moved = toMove.filter(t => result.ok.contains(t.name) && !changed.contains(t.name))
        val (visibleFailed, hiddenFailed) = result.failed.partition { case (n, _) => visible(n) }
        val (visibleChanged, hiddenChanged) = toMove.map(_.name).filter(changed.contains).partition(visible)
        val warnings = Seq.newBuilder[String]
        visibleChanged.foreach { n =>
            warnings += "Tap " + n + " changed while the pipeline was being renamed and was not re-pointed to " + newName +
                "; check its target pipeline and re-point it if needed"
        }
        if (hiddenChanged.nonEmpty)
            warnings += hiddenChanged.size + " tap(s) you cannot see changed while the pipeline was being renamed and were not re-pointed to " +
                newName + "; an administrator can re-point them"
        if (hiddenFailed.nonEmpty)
            warnings += hiddenFailed.size + " tap(s) you cannot see could not be re-pointed to " + newName + "; an administrator can re-point them"
        RepointReport(moved, visibleFailed, warnings.result())
    }
}
