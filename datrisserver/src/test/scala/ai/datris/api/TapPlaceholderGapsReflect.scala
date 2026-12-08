package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model.TapConfig

/** Builds the values plans/stories/tap-placeholder-name-and-small-gaps.md
  * adds (Gap C, C2 = a), by reflection, so the specs compile before the
  * fields exist (the [[ai.datris.util.TapDefinitionWritesReflect]] pattern).
  * A missing field fails only the test that needs it, with an AssertionError
  * naming the field and the shape the specs expect.
  *
  * {{{
  * object TapReferenceRules {
  *   case class Lookups(
  *     allTaps: () => Seq[TapConfig],
  *     secretOwner: String => Option[Option[String]],
  *     repoPathPrefix: () => String,
  *     // NEW, last: the enabled code repository's recorded earlier path
  *     // prefixes (TapScriptOwnership.earlierOf); read only when rule 6
  *     // judges a repository path that is not under the current prefix.
  *     repoEarlierPrefixes: () => Seq[String] = () => Nil
  *   )
  * }
  * object TapAPIController {
  *   case class TapSaveIO(..., repoPathPrefix: () => String = ...,   // nine fields on v1.65.0
  *     // NEW, tenth and last: what the save core hands rule 6 as the earlier prefixes
  *     repoEarlierPrefixes: () => Seq[String] = () => <the enabled CodeRepoConfig's earlier prefixes, Nil for none>)
  * }
  * }}} */
private[datris] object TapPlaceholderGapsReflect {

    private val Story = "plans/stories/tap-placeholder-name-and-small-gaps.md"

    private def earlierConstructor(c: Class[_], arity: Int) =
        c.getConstructors.find(k => k.getParameterCount == arity && k.getParameterTypes.last == classOf[Function0[_]])

    /** `Lookups(allTaps, secretOwner, repoPathPrefix, repoEarlierPrefixes)`, or an AssertionError naming the field. */
    def lookups(
        allTaps: () => Seq[TapConfig],
        secretOwner: String => Option[Option[String]],
        repoPathPrefix: () => String,
        earlier: () => Seq[String]
    ): TapReferenceRules.Lookups =
        earlierConstructor(classOf[TapReferenceRules.Lookups], 4) match {
            case Some(k) => k.newInstance(allTaps, secretOwner, repoPathPrefix, earlier).asInstanceOf[TapReferenceRules.Lookups]
            case None =>
                throw new AssertionError(
                    "TapReferenceRules.Lookups has no fourth field repoEarlierPrefixes: () => Seq[String] (added by " + Story + ", C2)"
                )
        }

    /** As [[lookups]] when the field exists, else the three-field Lookups
      * (the earlier prefixes then count for nothing, as on v1.65.0). For pins
      * whose outcome is the same either way. */
    def lookupsOrToday(
        allTaps: () => Seq[TapConfig],
        secretOwner: String => Option[Option[String]],
        repoPathPrefix: () => String,
        earlier: () => Seq[String]
    ): TapReferenceRules.Lookups =
        earlierConstructor(classOf[TapReferenceRules.Lookups], 4) match {
            case Some(k) => k.newInstance(allTaps, secretOwner, repoPathPrefix, earlier).asInstanceOf[TapReferenceRules.Lookups]
            case None => TapReferenceRules.Lookups(allTaps, secretOwner, repoPathPrefix, () => Nil)
        }

    /** `io` with `repoEarlierPrefixes = earlier` appended, or an AssertionError naming the field. */
    def saveIOWithEarlier(io: TapAPIController.TapSaveIO, earlier: () => Seq[String]): TapAPIController.TapSaveIO = {
        // v1.65.0's TapSaveIO has nine fields; the story's has ten, the last
        // one the earlier prefixes (replaced here when `io` already has it).
        val WithEarlier = 10
        earlierConstructor(classOf[TapAPIController.TapSaveIO], WithEarlier) match {
            case Some(k) =>
                val args = io.productIterator.map(_.asInstanceOf[AnyRef]).toSeq.take(WithEarlier - 1) :+ earlier
                k.newInstance(args: _*).asInstanceOf[TapAPIController.TapSaveIO]
            case None =>
                throw new AssertionError(
                    "TapAPIController.TapSaveIO has no last field repoEarlierPrefixes: () => Seq[String] (added by " + Story + ", C2)"
                )
        }
    }
}
