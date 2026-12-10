package ai.datris.controller

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model.{DatrisException, PipelineConfig, PipelineMetadata, ScratchResult, Status}
import ai.datris.util.{FixSuggestion, StatusUtil}

import java.lang.reflect.InvocationTargetException
import java.util.concurrent.CopyOnWriteArrayList

/** Seams for plans/stories/pipeline-rename-during-tap-run.md, Part 1
  * (StreamNotifierMissingPipelineSpec, UploadDuringRenameSpec).
  *
  * Seam the story needs and does not name (FileNotifier's shape, so a spec
  * can drive a stream run with no MongoDB):
  * {{{
  * class StreamNotifier private[controller] (
  *     statusUtil: StatusUtil,
  *     archiveMetadata: (String, PipelineMetadata) => Unit, // pipelineToken, metadata: the archived-metadata row write
  *     readConfig: String => PipelineConfig                // the stored config by name (null = not stored)
  * ) // (parameters matched by type, any order)
  * }}}
  * `processWith` and `process(config, data)` write the archived-metadata
  * row through `archiveMetadata` and read a stored config (no override)
  * through `readConfig`; the existing `new StreamNotifier(statusUtilOverride)`
  * and `new StreamNotifier()` keep their production defaults. Built by
  * reflection here so this tree compiles before the seam exists. */
object StreamNotifierSeams {

    /** The 3-argument constructor, or None while it does not exist. */
    def notifier(su: StatusUtil, readConfig: String => PipelineConfig, archive: (String, PipelineMetadata) => Unit): Option[StreamNotifier] =
        classOf[StreamNotifier].getDeclaredConstructors.find { c =>
            val p = c.getParameterTypes.toSeq
            p.size == 3 && p.contains(classOf[StatusUtil]) && p.contains(classOf[Function1[_, _]]) && p.contains(classOf[Function2[_, _, _]])
        }.map { c =>
            c.setAccessible(true)
            val args: Array[AnyRef] = c.getParameterTypes.map { t =>
                if (t == classOf[StatusUtil]) su: AnyRef
                else if (t == classOf[Function1[_, _]]) readConfig: AnyRef
                else archive: AnyRef
            }
            try c.newInstance(args: _*).asInstanceOf[StreamNotifier]
            catch { case e: InvocationTargetException => throw e.getCause }
        }

    val SeamMissing: String =
        "seam missing (Part 1): StreamNotifier(statusUtil: StatusUtil, archiveMetadata: (String, PipelineMetadata) => Unit, " +
            "readConfig: String => PipelineConfig), see StreamNotifierSeams"

    /** The production text of a status write whose run has no archived-metadata row (StatusUtil L357 at v1.66.0). */
    def lookupText(token: String): String = "Internal error, pipelineToken: " + token + " was not found in the NoSQL table"

    /** Every exception in `e`'s cause chain, `e` first. */
    def chain(e: Throwable): List[Throwable] = Iterator.iterate(e)(_.getCause).takeWhile(_ != null).take(20).toList

    def text(e: Throwable): String = chain(e).map(c => c.getClass.getName + ": " + String.valueOf(c.getMessage)).mkString(" <- ")

    /** A real StatusUtil whose store write is replaced: each event is resolved
      * to a pipeline name exactly as production resolves it (the real
      * `getPipelineName`, by reflection), over an archived-metadata table
      * holding `rows` (pipelineToken -> pipeline). This spec has no MongoDB, so
      * a resolution that reads the store is answered from `rows`, and a token
      * with no row throws the production text ([[lookupText]]). Nothing is
      * stored. Events: (state, code, description, resolved pipeline name). */
    class StoreLessStatusUtil(rows: java.util.Map[String, String]) extends StatusUtil {
        val events = new CopyOnWriteArrayList[(String, String, String, String)]()

        override protected def write(status: Status, fix: FixSuggestion, scratchResult: ScratchResult): Unit = {
            val name = resolve(status.filename, status.pipelineToken)
            events.add((status.state, status.code, status.description, name))
            ()
        }

        private def resolve(filename: String, token: String): String = {
            val m = classOf[StatusUtil].getDeclaredMethods
                .find(m => m.getName.endsWith("getPipelineName") && !m.getName.contains("$anonfun") && m.getParameterCount == 2)
                .getOrElse(throw new AssertionError("StatusUtil.getPipelineName(filename, pipelineToken) not found"))
            m.setAccessible(true)
            try m.invoke(this, filename, token).asInstanceOf[String]
            catch {
                case ite: InvocationTargetException =>
                    ite.getCause match {
                        case d: DatrisException => throw d
                        case _ =>
                            // The real method read the archived-metadata table: answer as the store would.
                            val row = if (token == null) null else rows.get(token)
                            if (row != null) row else throw new DatrisException(lookupText(token))
                    }
            }
        }
    }
}
