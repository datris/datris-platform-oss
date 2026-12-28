# Release Notes

## v1.70.0 — December 28, 2026

**Two new models are selectable for the Assistant and for code generation, and this release carries security updates across the server, the UI, and the bundled images.**

- **Claude Opus 5.6 and GPT-6.3 Astra.** Both appear in the model lists for the Assistant and for code generation. The recommended models are unchanged, so nothing switches unless you pick one. On Amazon Bedrock, Claude Opus 5.6 is listed under its cross-region id.
- **Security updates.** The embedded web server, the HTTP and Kafka client libraries, UI build dependencies, the bundled object store, and operating-system packages in every image are updated to versions that fix known vulnerabilities.

**Before you upgrade:**

- **Kafka brokers must run Kafka 2.1 or newer.** The Kafka destination and the Kafka consumer now use a newer client that does not talk to older brokers. The bundled broker is unaffected.
- **Claude Opus 5.6 needs 30-day data retention on your Anthropic organization.** An organization that runs under zero data retention and has not been approved for this model should stay on Claude Opus 5.5.

**Upgrading:** update the CLI first (`pip install -U datris-mcp-server` or `brew upgrade datris`) and run `datris doctor --pre-upgrade`, then `docker compose pull && docker compose up -d`. All images changed, including the bundled object store; data already stored stays in place. Nothing is migrated, and your configured models are kept.
