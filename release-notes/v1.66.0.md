# Release Notes

## v1.66.0 — December 8, 2026

**A tap remembers who wrote its script, the remaining tap and approval rules are enforced, and changes made to a tap at the same moment no longer replace each other.**

- **A tap remembers who wrote its script.** The script's author is now stored on the tap, so the limits that follow the author no longer lapse as version history grows. The Change owner dialog shows the author.
- **The tap ownership conditions `datris doctor` warned about are now enforced.** A tap owned by a key that may not load into the tap's target pipeline no longer runs, and a tap cannot be handed to such a key. When a script author's name belongs to both a user and a key, the script is held to both.
- **A tap whose script author no longer exists reads nothing through the platform until someone takes the script over.** This is stricter than the previous release announced. See "Before you upgrade".
- **Approvals by users limited to some catalogs.** Such a user can no longer approve a request made by an agent key; the request stays pending for a user who is not limited. Their approval of another user's chat request runs with the narrower of the two users' access.
- **Changes at the same moment no longer replace each other.** Two creates of the same tap name give one tap and one refusal. A restore, a recovery revert, a catalog rename or removal and a pipeline rename leave a tap that changed underneath as it is, and tell you.
- **A tap left marked as running clears itself.** After a restart it is marked failed with the reason and runs at its next scheduled time. It no longer waits for a manual run.
- **Catalog placeholder names are reserved.** A tap can no longer be created under the name a catalog uses for its placeholder. Existing taps with such a name keep working and are now listed, counted and exported like any other tap.
- **Generating a script without naming a tap is checked.** The request is held to the same secret rule as a named one.
- **Earlier path prefixes count again.** With tap scripts in a code repository, a script stored under a prefix you recorded as an earlier one is inside the tap script area.
- **Security hardening.** Several fixes tighten what limited users and API keys can do with taps and approvals. We recommend upgrading.

**Before you upgrade,** on your current version:

- **Run `datris doctor` and take over the script of every tap it lists for a script editor that no longer exists.** Do the same for any tap whose script was last changed by an API key you have since revoked or a user you have since deleted, even if doctor does not list it. After the upgrade such a tap is still scheduled, but its script reads no pipelines or taps and fails if it depends on them, until the script is taken over. The previous release said these taps would keep reading within their own catalog; they do not.
- **Taps owned by a key that may not load into their target pipeline:** point the tap at a pipeline the key may load into, or change the tap's owner.
- **Pending approvals:** have a user who is not limited to specific catalogs decide any request made by an agent key.
- **Stop the old server before starting the new one.** An approval approved on the old version and carried out on the new one can fail and must be requested again.

**Upgrading:** update the CLI first (`pip install -U datris-mcp-server` or `brew upgrade datris`) and run `datris doctor --pre-upgrade`, then `docker compose pull && docker compose up -d`; the server, UI and MCP server images changed. Nothing is migrated. On first start the server records each tap's script author in the background and resets taps left marked as running. Things to check:

- **`datris doctor` in scripts.** The tap ownership findings are now errors, so a run that exited 1 for them exits 2. A tap named like a catalog placeholder is a new warning. The approvals check no longer warns.
- **Tap scripts in a code repository, outside the path prefix.** Scheduled runs of these taps still work in this release and log a daily warning. The next release stops them. Move each script into the tap script area, or record the earlier prefix.
- **Runs that are not retried.** A run that fails because its script's reads were refused for a missing author is not retried and is not sent to the recovery agent. The error says to take the script over.
- **Taps that were marked as running** when the server last stopped show as failed once, with a message saying the server restarted.
- **Automation that creates or moves taps.** A create that collides with another answers a conflict and can be retried. A catalog rename that leaves a tap behind lists it as failed; move that tap by saving it, since sending the rename again is refused.
- **Automation that saves taps.** The script author and run details are set by the server and ignored in a save.
- **Audit log reports.** Refused approvals and refused tap runs add denied rows.

Agents using the published skill get the updated guidance with skill 1.7.38.
