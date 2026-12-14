# Release Notes

## v1.67.0 — December 10, 2026

**Scheduled runs of repository-stored taps outside the tap script area now stop, agent policy overrides apply everywhere an item can be acted on, a server that fails to start says so with its exit status, and the Assistant shows the destinations you have not set up yet.**

- **Repository-stored taps outside the tap script area no longer run on schedule.** This is the change the previous release announced. The run fails before the script is read, with a message that names the fix. It is not retried and is not sent to the recovery agent. Viewing the script, its history, moving its storage and pulling from the repository keep working.
- **A per-pipeline or per-tap agent policy override applies on every action that touches the item.** That includes delete, upload, stopping a run and revealing protected values, however the request names the item. A catalog-wide action follows the strictest rule among the items it touches. When a request does not say clearly which item it means, the strictest stored rule applies.
- **A server that fails to start exits with status 1** and ends its log with one plain line naming the step that failed. `datris doctor` reports a stopped or restarting server container, and no longer suggests an upgrade for a server that is still starting.
- **The Assistant shows the destinations that are not set up.** When it asks where data should land, the card lists the other supported destinations underneath the choices. Hover to see what is missing; click to open that destination's documentation. Users who can open Configuration get a "Set up a destination" link, and a destination set up meanwhile becomes a choice on the same card.
- **A starting server says "Server is starting".** Requests during startup get a clear answer that says to retry in a second, instead of an error.
- **An approval covers exactly the request that was approved.** The audit log shows who asked, who approved and whose access ran, and a change made through an approval records the requester as its author with the approver beside it.
- **A pipeline renamed while a tap run or upload is under way.** The run follows the rename when the tap already points at the new name and says so; otherwise it fails in plain words. Nothing is dropped unseen.
- **API key and secret changes are safer when the secret store is unreachable.** A change is refused instead of being made against a store that could not be read, two changes at the same moment both survive, and requests during an outage are told the key could not be checked instead of being told the key is wrong. The server log stays readable during an outage.
- **`All` and `Uncataloged` are reserved catalog names.** Existing items and grants keep working; new assignments of these names are refused.
- **Security hardening.** Several fixes tighten what agent keys can do under the agent policy and how approvals are carried out. We recommend upgrading.

**Before you upgrade,** on your current version:

- **Run `datris doctor` and clear every tap it lists as stored outside the tap script area.** Move the script to built-in storage and back, or record the earlier path prefix. Otherwise the tap's schedule stops after the upgrade.
- **Look for catalogs named `All` or `Uncataloged`** and rename them. A user whose only editable catalog has one of these names cannot add items to it until it is renamed.
- **If agents work under the agent policy:** an agent that saves an existing pipeline or tap again is now judged by the stricter of the create and update rules, on every install, with or without overrides. Review the rules for both actions.
- **Stop every old server before starting the new one.**

**Upgrading:** update the CLI first (`pip install -U datris-mcp-server` or `brew upgrade datris`) and run `datris doctor --pre-upgrade`, then `docker compose pull && docker compose up -d`; the server, UI and MCP server images changed. Nothing is migrated. Things to check:

- **Supervisors and restart policies.** A failed start now exits 1 where it exited 0. With a restart policy of `on-failure`, a permanent misconfiguration becomes a restart loop.
- **Clients and scripts during a restart or a secret store outage.** Requests answer "try again shortly" (503) where some answered an internal error or a rejected key. Treat it as retryable.
- **`datris doctor` in scripts.** A server that is starting or failed to start exits 3 where it exited 2. Two new warnings can turn exit 0 into 1: a stored catalog with a reserved or unusual name, and a policy override that can never apply.
- **Audit log exports.** Rows of an approved request gain columns at the end of the CSV; a reader that checks the exact header or column count needs updating. Rows for stopping a run, revealing values and catalog actions name the pipeline or catalog they acted on, so saved filters on the old values stop matching new rows.
- **Log alerts.** The line for a rejected API key now ends with the route and address, and key-check failures during a secret store outage are logged once and then at most once a minute.
- **Agents under the agent policy.** More requests are refused or held for approval when a per-pipeline or per-tap override exists. An agent that was relying on a route the override did not reach will now be stopped there.

Agents using the published skill get the updated guidance with skill 1.7.45.
