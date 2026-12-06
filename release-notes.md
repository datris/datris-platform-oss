# Release Notes

## v1.65.0 — December 6, 2026

**Row functions keep values in their own columns, the tap access rules `datris doctor` has been reporting are now enforced, and changes to one tap at the same time no longer undo each other.**

- **Row functions keep values in their own columns.** When a pipeline's source and destination list columns in a different order, or the destination has a column the file does not, each value now lands in its own column. Loads that put values in the wrong column, or failed, now load correctly.
- **Change a tap's owner from the UI.** Administrators get a Change owner action on each tap. The result shows whose access the tap's runs are held to, and offers "Take over the script" when the previous script editor's limits would still apply.
- **The tap rules `datris doctor` has been reporting are now enforced.** A tap's script must be in the tap script area. A user or key limited to some catalogs can point a tap only at its own script or one it can read, and can use only the secrets its access covers. A run is refused before the script starts when the tap's owner may not load into the target pipeline, or no longer exists.
- **A tap script reads only what the people behind the tap may read.** With API keys on, what a script reads through the platform is held to the tap's owner and whoever last edited its script. A test is held to whoever runs it.
- **AI script review needs permission to change the tap.**
- **Changes to one tap at the same time no longer undo each other.** A run that ends during a save, a delete or an owner change leaves the other change in place, and edits made during a run survive it. A change that would collide is refused with a message asking you to retry, and nothing is written.
- **Failed scheduled tap runs are recorded as failures in the audit log.** They were recorded as successful before.
- **`datris doctor` warns earlier.** New warnings list approvals given by users limited to some catalogs, and tap ownership conditions that the next release will enforce.
- **Security hardening.** Several fixes tighten what limited users and API keys can do with taps, and the base images and the bundled object store image are updated. We recommend upgrading.

**Upgrading:** update the CLI first (`pip install -U datris-mcp-server` or `brew upgrade datris`) and run `datris doctor --pre-upgrade`, then `docker compose pull && docker compose up -d`; the server, UI, MCP server and tap runner images changed, and the compose file moves to a newer object store image. Nothing is migrated; one index is added to the tap version history at startup. Things to check:

- **Taps listed by `datris doctor`.** A tap the tap checks report as an error is refused after the upgrade: it will not save, test or run until it is fixed. The message for each tap says what to do, usually change its owner or store its script again.
- **`datris doctor` in scripts.** The tap checks now report errors, so a run that exited 1 for them exits 2.
- **Taps owned or last edited by a limited key.** With API keys on, their scripts read less through the platform than before. An administrator can change the owner, or take the script over, to replace those limits. With API keys off nothing is narrowed.
- **Audit log reports.** Scheduled tap runs that fail now count as failures, so failure counts can rise without anything new going wrong.
- **Automation that saves taps.** A save no longer changes a tap's run status, test status or owner, whatever the request says. A save that collides with another change is refused and can be retried. When an access check cannot be completed the request is refused, not let through.
- **A tap left marked as running after a restart** is not scheduled until you run it once by hand.
- **Row-function pipelines.** When source and destination columns differ, records sent to REST and message destinations change shape to match the destination. A column the function returns for only some rows loads empty in the others. A run fails, naming the columns, when a key, merge or partition column that only the function provides has no value in some row.
- **New API keys cannot be labelled `anonymous`, `recovery-agent`, `system` or `agent`.** Existing keys keep working.

Agents using the published skill get the updated guidance with skill 1.7.31.
