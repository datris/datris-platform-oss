# Release Notes

## v1.69.0 — December 15, 2026

**Datris now keeps a record of every read of pipeline data: who read it, on whose behalf, which dataset, by which route, and how much. Admins can browse, filter and export it, and agents can query it.**

- **Data access ledger.** Every query, search and data lookup through Datris writes one record: the caller, the dataset and pipeline it touched, the route, the number of rows returned, and whether it worked. Row values and SQL text are never stored.
- **Free-form SQL is matched to the datasets it reads.** For SQL you write, and SQL the AI writes for a natural-language question, the ledger names each table read and the pipeline that loads it. A table Datris did not load is marked as not a Datris dataset. When Datris cannot be sure which table a statement reads, the record is flagged as unresolved with the reason; it is never guessed.
- **API keys can name the person and team they work for.** Set an owner and a team when you issue a key, or edit them later from the Keys screen. Reads made with the key carry both, so you can answer "which team's agents read this dataset".
- **A Data Access view for admins.** A new view under Configuration, beside the Audit Log, lists reads with filters for dataset, pipeline, caller, owner, team, route and time, and exports to CSV.
- **Agents can ask who read what.** A new agent tool returns ledger records to callers allowed to read the ledger. Access is limited to admins and keys granted the new ledger-read permission; keys limited to specific catalogs and restricted users cannot see it.
- **Incident evidence names the readers of affected data from the ledger.** Incidents list who read downstream data without read auditing having to be switched on, and say which source the list came from.
- **`datris doctor` reports the size of the ledger.**
- **The Audit Log and Data Access views use the full width of the page.**

**Before you upgrade:**

- **The ledger is on by default and keeps records forever.** It grows with read volume. You can set an expiry in days or turn it off in the server settings; see the Data Access Ledger page in the docs. Watch its size with `datris doctor`.
- **Reads are never refused or slowed by the ledger in the default mode.** If the ledger cannot keep up, records are dropped and counted. A strict mode that refuses a read when it cannot be recorded is available and is off by default.
- **Installs that audit reads for incident evidence.** For the first week after upgrading, incident readers come from both the ledger and the audit log. After that the ledger answers alone and matches by exact dataset, so the list can differ from before.
- **Scripts that pin `datris doctor` output or the agent tool count** see one new doctor row and one new tool (91 in total).

**Upgrading:** update the CLI first (`pip install -U datris-mcp-server` or `brew upgrade datris`) and run `datris doctor --pre-upgrade`, then `docker compose pull && docker compose up -d`. The server, UI and MCP server images all changed. Nothing existing is migrated, moved or rewritten; existing keys work unchanged until an admin sets an owner or team. Things to know:

- **Some SQL is recorded as unresolved.** Statements using engine-specific syntax the ledger does not yet understand are recorded and flagged without table names. The read itself is unaffected.
- **Reads through a view or a function** are recorded without a dataset; the ledger does not look inside views.
- **Tables whose names look like system tables** (starting `pg_` on Postgres or `sys` on SQL Server) are matched only when read by their schema-qualified name.
- **More than one server on the same install.** A pipeline saved on one server is recognised by the others' ledgers within about a minute.
- **Rolling back to an earlier version** keeps ledger records in place but unused. A key revoked on the earlier version loses its owner and team.
