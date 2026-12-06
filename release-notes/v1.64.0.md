# Release Notes

## v1.64.0 — November 30, 2026

**Loads that are refused change nothing, overlapping runs keep every new column, and messages that say what is true.**

- **A refused run changes nothing.** When a file is missing a required column, the whole run is refused before any destination is written and before the stored schema is touched. Before, one destination could load while another refused, and a new column could be kept from a file that was then refused.
- **Overlapping runs keep every new column.** Two runs of the same pipeline that each add a column both keep theirs in the stored schema.
- **Object store pipelines accept columns in a different order.** A file is matched to the destination by column name when every source column is a destination column and no name repeats. When it cannot be, the message says why.
- **A byte-order mark is no longer part of the first column's name.** CSV files saved with one now load their first column correctly.
- **Object store queries skip stray files.** A location that also holds a README or other non-data file answers with the data and a count of the files left out.
- **Pipeline editors can upload validation schema files.** Uploading JavaScript still needs the configuration permission.
- **Changing a pipeline's destination tells you what is left behind.** The save succeeds with a warning naming the earlier table or location, which is not deleted.
- **Clearer partition messages.** The messages for adding and removing partitioning were swapped and are corrected. Editing the partition columns saves with a warning that existing data keeps the partitioning it already has.
- **Job status by pipeline name is exact.** Asking for one pipeline's jobs returns only that pipeline's jobs, and is faster on large histories.
- **Destination types are not offered where they cannot apply.** A pipeline that also writes to an object store shares its schema with it, so typed destination columns are refused with that reason.
- **Shorter error messages.** Upload and query errors no longer include long internal traces.

**Upgrading:** update the CLI first (`pip install -U datris-mcp-server` or `brew upgrade datris`) and run `datris doctor --pre-upgrade`, then `docker compose pull && docker compose up -d`; the server, UI and MCP server images changed. Nothing is migrated; one index is added to the job status history at startup. Things to check:

- **Pipelines with more than one destination.** A file missing a column one destination requires now loads nowhere. Before, the other destination could load.
- **Job status filtered by pipeline name** matches the name exactly, including letter case.
- **CSV files with a byte-order mark.** If an earlier load added a second copy of the first column (same name, loaded from marked files), new loads fill the real column and leave that copy empty. Remove the copy from the pipeline's schema when convenient.
- **Scripts that read warning or error text.** Partition messages, upload refusals and query errors have new wording.
- **Destination types on a pipeline that also writes to an object store** are refused.

Agents using the published skill get the updated guidance with skill 1.7.27.
