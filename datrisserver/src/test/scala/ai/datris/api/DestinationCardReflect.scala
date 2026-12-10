package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import com.google.gson.JsonArray

import java.lang.reflect.{InvocationTargetException, Method}
import scala.collection.JavaConverters._

/** Reaches the member plans/stories/assistant-destination-card-not-set-up.md
  * adds, by name, so its specs compile before it exists (the
  * [[ai.datris.util.TapRepositoryGuardReflect]] pattern). A missing member
  * fails only the test that needs it, with an AssertionError naming the
  * member and the shape the specs expect. Once it exists these calls keep
  * working unchanged.
  *
  * The seam:
  * {{{
  * object AssistantAPIController {
  *   /** Pure: the normalised `ask_user` questions with `kind` kept only on
  *     * the first question that carries `kind: "destination"` AND has an
  *     * option label matching an available destination's display name
  *     * (case-insensitive, punctuation ignored, plus Postgres / Mongo); that
  *     * question gains `notSetUp: [{name, label, needs}]` when non-empty.
  *     * Never mutates `questions`. */
  *   private[datris] def destinationQuestionExtras(questions: JsonArray, available: Seq[String]): JsonArray
  * }
  * }}}
  * The second parameter may also be a `java.util.List[String]`. */
private[datris] object DestinationCardReflect {

    val Story = "plans/stories/assistant-destination-card-not-set-up.md"

    private val Shape = "AssistantAPIController.destinationQuestionExtras(questions: JsonArray, available: Seq[String]): JsonArray"

    private def method: Option[Method] = {
        val cls = AssistantAPIController.getClass
        (cls.getDeclaredMethods.toSeq ++ cls.getMethods.toSeq).find { m =>
            (m.getName == "destinationQuestionExtras" || m.getName.endsWith("$$destinationQuestionExtras")) &&
            m.getParameterCount == 2 && m.getParameterTypes()(0) == classOf[JsonArray]
        }
    }

    /** `AssistantAPIController.destinationQuestionExtras(questions, available)`. */
    def extras(questions: JsonArray, available: Seq[String]): JsonArray = {
        val m = method.getOrElse(throw new AssertionError("missing (added by " + Story + "): " + Shape))
        val second: AnyRef = m.getParameterTypes()(1) match {
            case p if p.isAssignableFrom(classOf[scala.collection.immutable.List[_]]) => available.toList
            case p if p.isAssignableFrom(classOf[java.util.ArrayList[_]]) => new java.util.ArrayList[String](available.asJava)
            case p => throw new AssertionError("destinationQuestionExtras's second parameter is " + p.getName + "; expected Seq[String]")
        }
        m.setAccessible(true)
        val out =
            try m.invoke(AssistantAPIController, questions, second)
            catch { case e: InvocationTargetException => throw e.getCause }
        out match {
            case a: JsonArray => a
            case other => throw new AssertionError("destinationQuestionExtras returned " + String.valueOf(other) + "; expected a JsonArray (" + Shape + ")")
        }
    }
}
