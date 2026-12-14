# Release Notes

## v1.68.0 — December 14, 2026

**CSV rows with empty cells are no longer lost or rejected, row functions get the right cells on files with special delimiters, and a MongoDB pipeline's delete only ever touches the database the pipeline loads into.**

- **Rows with empty cells pass through row functions.** A row whose last cells are empty, or whose cells are all empty, no longer fails a JavaScript or REST row function. The function receives an empty string for each of those cells.
- **Row functions get the real cells on files delimited by `|` and other special characters.** Files delimited by `|`, `.`, `*`, `+`, `?`, `^` or `$` used to hand row functions shifted or broken-up values.
- **One-column files keep their empty rows.** A row whose only value is a quoted empty value (or, with trimming on, only spaces) is loaded as a row with no value. Before, such rows could disappear, and a load that keeps one column of a wider file lost the rows where that column was empty. A blank line in a file is still not a row.
- **The reported record count equals the rows loaded.** In the cases above the count used to be higher than what the destination received. Row-count and AI data-quality rules now see the true rows.
- **MongoDB destination: one answer to "which database".** Loading, deleting, resetting and the sharing checks now agree on the database a pipeline uses. Deleting or resetting a pipeline that was stored without a usable database name no longer removes a collection in a database it never wrote to; that step is skipped with a warning and the delete goes ahead.
- **A MongoDB pipeline saved with a blank database name gets the configured MongoDB database.** Saving it again with a blank name keeps the database it already has. A name that could never work is refused when the pipeline is saved, and a load into such a name fails at once with a clear message.
- **`datris doctor` lists MongoDB pipelines without a usable database name,** and pipelines that still hold the placeholder name.
- **Deleting a pipeline with a Databricks destination answers within the stated 30 seconds** when the workspace host name cannot be looked up.

**Before you upgrade:**

- **One-column pipelines with a required, key or partition column.** Rows with an empty value used to vanish; they now fail the run so you can see them. Decide whether the column should allow empty values or the source should stop sending them.
- **Row functions on `|`-delimited files (or the other delimiters listed above).** If a script works around shifted cells, remove the workaround.
- **AI data-quality rules and AI transformations on one-column files.** Their scripts now see empty rows. A not-null or row-count rule can start failing, and a script that skipped empty rows now processes them. Review them.
- **MongoDB pipelines.** After upgrading, run `datris doctor` and save again, with an explicit database name, every pipeline it lists under the MongoDB destination database check.

**Upgrading:** update the CLI first (`pip install -U datris-mcp-server` or `brew upgrade datris`) and run `datris doctor --pre-upgrade`, then `docker compose pull && docker compose up -d`; only the server image changed. Nothing is migrated, moved or rewritten. Things to check:

- **Tables loaded by truncate-and-load grow** on the next run by the rows that used to be lost. Tables loaded by append are not backfilled.
- **A one-column AI transformation that outputs an empty quoted value** now loads it as no value where it loaded an empty string. A required text column that accepted the empty string now fails.
- **New MongoDB pipelines saved with a blank database name** land in the configured MongoDB database where they landed in the database named in the Postgres settings. On a default install both are `datris`, so nothing changes. Existing pipelines keep their stored name.
- **`datris doctor` in scripts.** The new MongoDB check can turn exit 0 into 1.
- **A Databricks delete on a slow name lookup** has less of the 30 seconds left for the connection and can report the table as not removed. Run the delete again; no data is touched.
- **One-column loads to the object store** read the staged file once more, so very large one-column files load slightly slower.
