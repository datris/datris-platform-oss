package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model.DatrisException

/** The one rule for a name that becomes Cypher text. Labels, relationship
  * types and the property names of a MERGE pattern cannot be query parameters,
  * so they are allow-listed rather than escaped: a name that passes holds no
  * backtick, space or escape sequence. Checked when a pipeline is saved and
  * again by [[GraphCypher]] when a statement is built. */
object GraphIdentifiers {

    /** Holds the writing pipeline's `destination.graph.ownerId` on every node a
      * load creates or updates. Truncate and delete go by it. */
    val StampProperty = "_datris_pipeline"

    /** Holds the writing pipeline's name. For people only: no statement may
      * select nodes by it, because a rename leaves it stale. */
    val NameProperty = "_datris_pipeline_name"

    private val Pattern = "[A-Za-z_][A-Za-z0-9_]{0,127}"

    /** `value`, or a `DatrisException` naming `path` (its place in the config). */
    def require(value: String, path: String): String = {
        if (value == null || !value.matches(Pattern))
            throw new DatrisException(
                "'" + path + "' value '" + Option(value).getOrElse("").take(140) +
                    "' is invalid: use a letter or _ followed by letters, digits and _, at most 128 characters"
            )
        value
    }

    /** `value` in backticks, after [[require]]. */
    def quote(value: String): String = "`" + require(value, "graph identifier") + "`"

    /** True for a column name the loader sets itself, in any case. */
    def isReservedProperty(name: String): Boolean =
        name != null && (name.equalsIgnoreCase(StampProperty) || name.equalsIgnoreCase(NameProperty))
}
