"""Host-side doctor checks against a faked subprocess runner.

Pins: the rule each check fires on, its status, the remediation text, exit
codes, and that secret VALUES never reach the report (only key names)."""
import json
import os
import sys

import pytest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))

import doctor as doc  # noqa: E402


@pytest.fixture(autouse=True)
def _no_multi_tenant_in_the_shell(monkeypatch):
    """The multi-tenant check reads MULTI_TENANT from the process environment;
    the developer's shell must not decide these tests. Tests that need it set
    it themselves."""
    monkeypatch.delenv("MULTI_TENANT", raising=False)


class FakeRunner(doc.Runner):
    """Answers subprocess calls from a table keyed by the joined argv.
    Unknown commands fail like a missing container would."""

    def __init__(self, responses, project_dir, compose_file=None, docker=True):
        super().__init__(compose_file=compose_file, project_dir=project_dir)
        self.responses = responses
        self.docker = docker
        self.calls = []

    def has_docker(self):
        return self.docker

    def run(self, args, timeout=60, input_text=None):
        key = " ".join(args)
        self.calls.append(key)
        for prefix, resp in self.responses.items():
            if key == prefix or key.startswith(prefix + " ") or key.endswith(" " + prefix):
                if isinstance(resp, tuple):
                    return resp
                return 0, resp, ""
        return 1, "", f"no fake for: {key}"


ANON = "a" * 64


def mounts(*entries):
    return json.dumps([{"Type": "volume", "Name": n, "Destination": d} for n, d in entries])


# 8. volumes.anonymous
def test_volumes_anonymous_flags_64_hex_volume(tmp_path):
    r = FakeRunner({
        "docker inspect -f {{json .Mounts}} postgres": mounts((ANON, "/var/lib/postgresql/data")),
        "docker inspect -f {{json .Mounts}} mongodb": mounts(("datris_mongodb-data", "/data/db")),
    }, str(tmp_path))
    res = doc.check_volumes_anonymous(r)
    assert res["status"] == "error"
    assert "postgres" in res["detail"]
    assert "mongodb" not in res["detail"]
    assert "cp -a /src/. /dst/" in res["remediation"]


def test_volumes_anonymous_ok_when_named(tmp_path):
    r = FakeRunner({
        "docker inspect -f {{json .Mounts}} postgres": mounts(("datris_postgres-data", "/var/lib/postgresql/data")),
    }, str(tmp_path))
    res = doc.check_volumes_anonymous(r)
    assert res["status"] == "ok"
    assert "postgres" in res["detail"]


def test_volumes_anonymous_ignores_non_data_mounts(tmp_path):
    # The vault image declares VOLUME /vault/logs — anonymous by design, not data.
    r = FakeRunner({
        "docker inspect -f {{json .Mounts}} vault": mounts(("datris_vault-data", "/vault/file"), (ANON, "/vault/logs")),
    }, str(tmp_path))
    assert doc.check_volumes_anonymous(r)["status"] == "ok"


def test_mcp_reachable_treats_auth_challenge_as_up(monkeypatch):
    import requests

    class Resp:
        def __init__(self, code):
            self.status_code = code

        def close(self):
            pass

    monkeypatch.setattr(requests, "get", lambda *a, **k: Resp(401))
    assert doc.check_mcp_reachable("http://x/sse")["status"] == "ok"
    monkeypatch.setattr(requests, "get", lambda *a, **k: Resp(502))
    assert doc.check_mcp_reachable("http://x/sse")["status"] == "error"

    def boom(*a, **k):
        raise requests.ConnectionError("refused")

    monkeypatch.setattr(requests, "get", boom)
    res = doc.check_mcp_reachable("http://x/sse")
    assert res["status"] == "error" and "docker compose ps mcp-server" in res["remediation"]


def test_volumes_dangling_recognizes_postgres_dir(tmp_path):
    r = FakeRunner({
        "docker volume ls -qf dangling=true": ANON + "\nnamed-vol\n",
        f"docker run --rm -v {ANON}:/v:ro alpine ls -A /v": "PG_VERSION\nbase\nglobal\n",
    }, str(tmp_path))
    res = doc.check_volumes_dangling(r)
    assert res["status"] == "warn"
    assert "postgres data dir" in res["detail"]
    # named dangling volumes (a disabled service's data) are not probed
    assert not any("named-vol" in c for c in r.calls)


# 9. env.not_forwarded
def test_env_not_forwarded_warns_on_unreferenced_key(tmp_path):
    (tmp_path / ".env").write_text("DATRIS_ENV=production\nOPENAI_API_KEY=sk-secret\nCOMPOSE_PROFILES=kafka\nEMPTY=\n")
    (tmp_path / "docker-compose.yml").write_text("services:\n  datris:\n    environment:\n      OPENAI_API_KEY: ${OPENAI_API_KEY:-}\n")
    r = FakeRunner({}, str(tmp_path))
    res = doc.check_env_not_forwarded(r)
    assert res["status"] == "warn"
    assert "DATRIS_ENV" in res["detail"]
    assert "OPENAI_API_KEY" not in res["detail"]
    assert "COMPOSE_PROFILES" not in res["detail"]
    assert "sk-secret" not in json.dumps(res)
    assert "build-standalone-compose.py" in res["remediation"]


def test_env_not_forwarded_ok_when_referenced(tmp_path):
    (tmp_path / ".env").write_text("DATRIS_ENV=production\n")
    (tmp_path / "docker-compose.yml").write_text('services:\n  datris:\n    environment:\n      DATRIS_ENV: "${DATRIS_ENV:-}"\n')
    assert doc.check_env_not_forwarded(FakeRunner({}, str(tmp_path)))["status"] == "ok"


def test_env_not_forwarded_ignores_update_check_switch(tmp_path):
    # DATRIS_UPDATE_CHECK is read by the doctor CLI from .env, not by a container.
    (tmp_path / ".env").write_text("DATRIS_UPDATE_CHECK=0\n")
    (tmp_path / "docker-compose.yml").write_text("services:\n  datris:\n    image: x\n")
    assert doc.check_env_not_forwarded(FakeRunner({}, str(tmp_path)))["status"] == "ok"


# 10. env.container_drift
def _compose_config(env):
    return json.dumps({"services": {"datris": {"container_name": "datris", "environment": env}}})


def test_env_container_drift_credential_key_is_error_and_value_hidden(tmp_path):
    r = FakeRunner({
        "docker compose config --format json": _compose_config({"MONGO_PASSWORD": "new-secret", "USEUSERAUTH": "false"}),
        "docker inspect -f {{json .Config.Env}} datris": json.dumps(["MONGO_PASSWORD=old-secret", "USEUSERAUTH=false", "PATH=/usr/bin"]),
    }, str(tmp_path))
    res = doc.check_env_container_drift(r)
    assert res["status"] == "error"
    assert "MONGO_PASSWORD" in res["detail"]
    assert "USEUSERAUTH" not in res["detail"]
    assert "force-recreate --no-deps datris" in res["remediation"]
    assert "old-secret" not in json.dumps(res) and "new-secret" not in json.dumps(res)


def test_env_container_drift_non_credential_is_warn_and_match_is_ok(tmp_path):
    r = FakeRunner({
        "docker compose config --format json": _compose_config({"TAPMAXOUTPUTMB": "200"}),
        "docker inspect -f {{json .Config.Env}} datris": json.dumps(["TAPMAXOUTPUTMB=100"]),
    }, str(tmp_path))
    assert doc.check_env_container_drift(r)["status"] == "warn"
    r = FakeRunner({
        "docker compose config --format json": _compose_config({"TAPMAXOUTPUTMB": "100", "PASSTHROUGH": None}),
        "docker inspect -f {{json .Config.Env}} datris": json.dumps(["TAPMAXOUTPUTMB=100"]),
    }, str(tmp_path))
    assert doc.check_env_container_drift(r)["status"] == "ok"


def test_env_container_drift_covers_the_codegen_runner(tmp_path):
    """datris-codegen-runner shares the tap runner's token: a stale TAP_RUNNER_TOKEN
    there is a credential drift like anywhere else."""
    assert "datris-codegen-runner" in doc.ENV_DRIFT_SERVICES
    config = json.dumps({"services": {"datris-codegen-runner": {
        "container_name": "datris-codegen-runner",
        "environment": {"TAP_RUNNER_TOKEN": "new-token", "CODEGEN_SCRATCH_DIR": "/scratch"}}}})
    r = FakeRunner({
        "docker compose config --format json": config,
        "docker inspect -f {{json .Config.Env}} datris-codegen-runner":
            json.dumps(["TAP_RUNNER_TOKEN=old-token", "CODEGEN_SCRATCH_DIR=/scratch"]),
    }, str(tmp_path))
    res = doc.check_env_container_drift(r)
    assert res["status"] == "error"
    assert "datris-codegen-runner" in res["detail"] and "TAP_RUNNER_TOKEN" in res["detail"]
    assert "force-recreate --no-deps datris-codegen-runner" in res["remediation"]
    assert "old-token" not in json.dumps(res) and "new-token" not in json.dumps(res)
    r = FakeRunner({
        "docker compose config --format json": config,
        "docker inspect -f {{json .Config.Env}} datris-codegen-runner":
            json.dumps(["TAP_RUNNER_TOKEN=new-token", "CODEGEN_SCRATCH_DIR=/scratch"]),
    }, str(tmp_path))
    res = doc.check_env_container_drift(r)
    assert res["status"] == "ok" and "datris-codegen-runner" in res["detail"]


def test_compose_orphans_handles_both_ps_json_shapes(tmp_path):
    for ps in (
        json.dumps([{"Service": "datris"}, {"Service": "ollama"}]),
        '{"Service": "datris"}\n{"Service": "ollama"}\n',
    ):
        r = FakeRunner({
            "docker compose config --services": "datris\nmongodb\n",
            "docker compose ps -a --format json": ps,
        }, str(tmp_path))
        res = doc.check_compose_orphans(r)
        assert res["status"] == "warn"
        assert "ollama" in res["detail"]
        assert res["remediation"] == "docker compose up -d --remove-orphans"


def test_vault_hcl_drift_uses_container_start_vs_file_mtime(tmp_path):
    hcl = tmp_path / "docker" / "vault.hcl"
    hcl.parent.mkdir()
    hcl.write_text('max_lease_ttl = "87600h"\n')
    os.utime(hcl, (1_800_000_000, 1_800_000_000))  # 2027 — after the container started
    r = FakeRunner({
        "docker inspect -f {{.State.StartedAt}} vault": "2026-09-01T10:00:00.123456789Z\n",
        "docker compose exec -T vault cat /vault/config/vault.hcl": 'max_lease_ttl = "87600h"\n',
    }, str(tmp_path))
    res = doc.check_vault_hcl_drift(r)
    assert res["status"] == "warn"
    assert "changed after the vault container started" in res["detail"]
    assert "--force-recreate vault" in res["remediation"]
    os.utime(hcl, (1_700_000_000, 1_700_000_000))  # 2023 — before
    assert doc.check_vault_hcl_drift(r)["status"] == "ok"
    r.responses["docker compose exec -T vault cat /vault/config/vault.hcl"] = 'max_lease_ttl = "768h"\n'
    assert doc.check_vault_hcl_drift(r)["status"] == "warn"


def test_build_stale_jar_compares_git_head(tmp_path):
    (tmp_path / "docker-compose.yml").write_text("services:\n  datris:\n    build: .\n")
    (tmp_path / ".git").mkdir()
    r = FakeRunner({"git rev-parse HEAD": "abcdef1234567890\n"}, str(tmp_path))
    res = doc.check_build_stale_jar(r, {"gitHeadCommit": "1234567890abcdef", "builtAtMillis": "1700000000000"})
    assert res["status"] == "warn"
    assert "abcdef123456" in res["detail"]
    assert "sbt clean assembly" in res["remediation"]
    assert doc.check_build_stale_jar(r, {"gitHeadCommit": "abcdef1234567890", "builtAtMillis": str(2_000_000_000_000)})["status"] == "ok"
    (tmp_path / "docker-compose.yml").write_text("services:\n  datris:\n    image: datrisai/datris-server:latest\n    #build: .\n")
    assert doc.check_build_stale_jar(r, {"gitHeadCommit": "x"})["status"] == "skip"


def test_vault_ai_slots_host_flags_missing_codegen(tmp_path):
    good = json.dumps({"data": {"data": {"provider": "anthropic", "endpoint": "https://x", "model": "m", "apiKey": "k"}}})
    r = FakeRunner({
        "docker compose exec -T datris cat /vault-token/token": "hvs.token\n",
        "docker compose exec -T -e VAULT_TOKEN=hvs.token -e VAULT_ADDR=http://127.0.0.1:8200 vault vault kv get -format=json secret/oss/ai-primary": good,
        "docker compose exec -T -e VAULT_TOKEN=hvs.token -e VAULT_ADDR=http://127.0.0.1:8200 vault vault kv get -format=json secret/oss/embedding": good,
        "docker compose exec -T -e VAULT_TOKEN=hvs.token -e VAULT_ADDR=http://127.0.0.1:8200 vault vault kv get -format=json secret/oss/codegen": (2, "", "No value found at secret/data/oss/codegen"),
    }, str(tmp_path))
    res = doc.check_vault_ai_slots_host(r)
    assert res["status"] == "error"
    assert "oss/codegen" in res["detail"]
    assert "vault kv put secret/oss/codegen" in res["remediation"]
    # A vault CLI that cannot talk to Vault at all is a skip, not "everything missing".
    r.responses = {"docker compose exec -T datris cat /vault-token/token": "hvs.token\n"}
    assert doc.check_vault_ai_slots_host(r)["status"] == "skip"


# Story: retire the multi-tenant setting (plans/stories/retire-multi-tenant-setting.md).
# `check_config_multi_tenant(runner, dotenv)`, id `config.multi_tenant`: an error
# when `.env` holds a true MULTI_TENANT or the running `datris` container holds
# a true MULTITENANT; ok when off or absent; skip without Docker and without an
# env file. "True" is every value the server's boolean parser reads as true:
# true / 1 / yes / on in any case, surrounding spaces ignored.
MT_ON = ["true", "TRUE", "True", "1", "yes", "YES", "on", "On", " true "]
MT_OFF = ["false", "FALSE", "False", "0", "no", "NO", "off", "Off", ""]
MT_CHECK = "config.multi_tenant"
MT_INSPECT = "docker inspect -f {{json .Config.Env}} datris"


def _datris_env(**env):
    return {MT_INSPECT: json.dumps(["PATH=/usr/bin"] + [f"{k}={v}" for k, v in env.items()])}


def _assert_plain_multi_tenant_error(res):
    assert res["id"] == MT_CHECK
    assert res["status"] == "error", res
    text = res["detail"] + " " + res["remediation"]
    assert "MULTI_TENANT" in text, res
    assert "no longer supported" in text.lower(), res
    # what to do: remove the setting, or stay on the version already running
    assert "remove" in res["remediation"].lower(), res
    assert "previous version" in text.lower() or "current version" in text.lower(), res
    assert "Traceback" not in text and "Exception" not in text, res


def test_config_multi_tenant_is_an_error_when_the_env_file_turns_the_setting_on(tmp_path):
    for value in MT_ON:
        r = FakeRunner({}, str(tmp_path))  # no datris container running
        _assert_plain_multi_tenant_error(doc.check_config_multi_tenant(r, {"MULTI_TENANT": value}))
    # read through the same `.env` parser the CLI uses, quoted or not
    for line in ("MULTI_TENANT=true\n", 'MULTI_TENANT="TRUE"\n', "export MULTI_TENANT=yes\n"):
        p = tmp_path / ".env"
        p.write_text("# install\nUSE_API_KEYS=true\n" + line)
        r = FakeRunner({}, str(tmp_path))
        _assert_plain_multi_tenant_error(doc.check_config_multi_tenant(r, doc.parse_dotenv(str(p))))


def _assert_running_server_multi_tenant_error(res):
    """On only in the running container: the advice is that the running server
    is in multi-tenant mode and that upgrading would switch it off."""
    assert res["id"] == MT_CHECK
    assert res["status"] == "error", res
    text = res["detail"] + " " + res["remediation"]
    assert "no longer supported" in text.lower(), res
    assert "running datris server is in multi-tenant mode" in res["detail"], res
    assert "upgrading would switch multi-tenant mode off" in res["remediation"].lower(), res
    assert doc.UPGRADE_DOCS_URL in res["remediation"], res
    assert "previous version" in res["remediation"], res
    # nothing to remove: .env and the shell no longer have it
    assert "remove multi_tenant" not in res["remediation"].lower(), res
    assert "Traceback" not in text and "Exception" not in text, res


def test_config_multi_tenant_is_an_error_when_the_running_container_has_it_on(tmp_path):
    for value in MT_ON:
        r = FakeRunner(_datris_env(MULTITENANT=value, USEAPIKEYS="true"), str(tmp_path))
        _assert_running_server_multi_tenant_error(doc.check_config_multi_tenant(r, {}))
        # `.env` holding it off counts as "no longer has it"
        _assert_running_server_multi_tenant_error(doc.check_config_multi_tenant(r, {"MULTI_TENANT": "false"}))


def test_config_multi_tenant_remediation_names_where_to_remove_it(tmp_path, monkeypatch):
    on_container = FakeRunner(_datris_env(MULTITENANT="true"), str(tmp_path))
    off_container = FakeRunner(_datris_env(MULTITENANT="false"), str(tmp_path))
    shell_place = "the shell environment that runs `docker compose`"
    for r in (on_container, off_container):
        # .env only
        monkeypatch.delenv("MULTI_TENANT", raising=False)
        res = doc.check_config_multi_tenant(r, {"MULTI_TENANT": "true"})
        _assert_plain_multi_tenant_error(res)
        assert "Remove MULTI_TENANT from .env (or set it to false)" in res["remediation"], res
        assert shell_place not in res["remediation"], res
        # shell only
        monkeypatch.setenv("MULTI_TENANT", "true")
        res = doc.check_config_multi_tenant(r, {})
        _assert_plain_multi_tenant_error(res)
        assert "Remove MULTI_TENANT from " + shell_place + " (or set it to false)" in res["remediation"], res
        assert "from .env" not in res["remediation"], res
        # both
        res = doc.check_config_multi_tenant(r, {"MULTI_TENANT": "yes"})
        _assert_plain_multi_tenant_error(res)
        assert "Remove MULTI_TENANT from .env and from " + shell_place in res["remediation"], res
        assert doc.UPGRADE_DOCS_URL in res["remediation"], res
    # without Docker the .env / shell wording is unchanged
    monkeypatch.delenv("MULTI_TENANT", raising=False)
    res = doc.check_config_multi_tenant(FakeRunner({}, str(tmp_path), docker=False), {"MULTI_TENANT": "on"})
    assert "Remove MULTI_TENANT from .env (or set it to false)" in res["remediation"], res


def test_config_multi_tenant_reads_an_env_file_inline_comment_as_compose_does(tmp_path):
    # Docker Compose: on an unquoted value a space then `#` starts a comment;
    # after a closing quote the rest of the line is ignored; `#` with no space
    # before it, or inside quotes, stays in the value.
    on_lines = (
        "MULTI_TENANT=true # switched on for tenants\n",
        "MULTI_TENANT=true   #note\n",
        'MULTI_TENANT="true" # note\n',
        "MULTI_TENANT='on' # note\n",
        "export MULTI_TENANT=yes # note\n",
    )
    off_lines = (
        "MULTI_TENANT=false # note\n",
        "MULTI_TENANT=true#note\n",
        "MULTI_TENANT='true # x' # y\n",
        "MULTI_TENANT= # note\n",
    )
    p = tmp_path / ".env"
    for line in on_lines:
        p.write_text("USE_API_KEYS=true\n" + line)
        r = FakeRunner({}, str(tmp_path), docker=False)
        _assert_plain_multi_tenant_error(doc.check_config_multi_tenant(r, doc.parse_dotenv(str(p))))
    for line in off_lines:
        p.write_text("USE_API_KEYS=true\n" + line)
        r = FakeRunner({}, str(tmp_path), docker=False)
        res = doc.check_config_multi_tenant(r, doc.parse_dotenv(str(p)))
        assert res["status"] == "ok", (line, res)
    # parse_dotenv itself is unchanged: other checks read the value as before
    p.write_text("A=1 # note\n")
    assert doc.parse_dotenv(str(p)) == {"A": "1 # note"}


def test_config_multi_tenant_is_ok_when_off_or_absent(tmp_path):
    for value in MT_OFF:
        r = FakeRunner(_datris_env(MULTITENANT=value), str(tmp_path))
        res = doc.check_config_multi_tenant(r, {"MULTI_TENANT": value})
        assert res["id"] == MT_CHECK
        assert res["status"] == "ok", (value, res)
    # absent from both `.env` and the container
    r = FakeRunner(_datris_env(USEAPIKEYS="true"), str(tmp_path))
    res = doc.check_config_multi_tenant(r, {"USE_API_KEYS": "true"})
    assert res["status"] == "ok", res
    # the compose default the container gets when `.env` leaves it out
    r = FakeRunner(_datris_env(MULTITENANT="false"), str(tmp_path))
    assert doc.check_config_multi_tenant(r, {})["status"] == "ok"


def test_config_multi_tenant_skips_without_docker_and_without_an_env_file(tmp_path):
    r = FakeRunner({}, str(tmp_path), docker=False)
    for dotenv in ({}, None):
        res = doc.check_config_multi_tenant(r, dotenv)
        assert res["id"] == MT_CHECK
        assert res["status"] == "skip", res
    # `.env` needs no Docker: a true value there is still reported
    _assert_plain_multi_tenant_error(doc.check_config_multi_tenant(r, {"MULTI_TENANT": "true"}))
    assert doc.check_config_multi_tenant(r, {"MULTI_TENANT": "false"})["status"] == "ok"
    assert not any(c.startswith("docker") for c in r.calls), r.calls


def test_config_multi_tenant_pre_upgrade_includes_it_and_the_report_exit_code_is_2_when_it_fires(tmp_path, monkeypatch):
    monkeypatch.setattr(doc, "check_mcp_reachable", lambda *a, **k: doc.result("mcp.reachable", "ok", ""))
    for docker in (True, False):
        r = FakeRunner({}, str(tmp_path), docker=docker)
        rows = doc.run_host_checks(r, "http://localhost:3000/sse", pre_upgrade=True, dotenv={"MULTI_TENANT": "true"})
        row = next((x for x in rows if x["id"] == MT_CHECK), None)
        assert row is not None, [x["id"] for x in rows]
        assert row["status"] == "error", row
        report = doc.merge_report(None, rows, "1", mode="pre-upgrade")
        assert doc.exit_code(report) == 2
        # off: the check passes and the run is as clean as before
        rows = doc.run_host_checks(r, "http://localhost:3000/sse", pre_upgrade=True, dotenv={"MULTI_TENANT": "false"})
        assert [x["status"] for x in rows if x["id"] == MT_CHECK] == ["ok"], rows
        assert doc.exit_code(doc.merge_report(None, rows, "1", mode="pre-upgrade")) == 0
    # the full run carries it too
    r = FakeRunner({}, str(tmp_path))
    rows = doc.run_host_checks(r, "http://localhost:3000/sse", dotenv={"MULTI_TENANT": "true"})
    assert [x["status"] for x in rows if x["id"] == MT_CHECK] == ["error"]


def _doctor_cli(tmp_path, monkeypatch, env_text):
    from click.testing import CliRunner
    import cli
    (tmp_path / ".env").write_text(env_text)
    monkeypatch.delenv("MULTI_TENANT", raising=False)
    monkeypatch.setattr(doc, "Runner", lambda compose_file=None, project_dir=None: FakeRunner({}, project_dir, docker=False))
    return CliRunner().invoke(cli.cli, ["doctor", "--pre-upgrade", "--project-dir", str(tmp_path)])


def test_config_multi_tenant_pre_upgrade_withholds_the_upgrade_command_when_it_fires(tmp_path, monkeypatch):
    res = _doctor_cli(tmp_path, monkeypatch, "USE_API_KEYS=true\nMULTI_TENANT=true\n")
    assert res.exit_code == 2, res.output
    assert MT_CHECK in res.output
    assert "MULTI_TENANT" in res.output
    assert "Ready to upgrade" not in res.output
    assert "docker compose pull" not in res.output


def test_config_multi_tenant_pre_upgrade_off_still_prints_the_upgrade_command(tmp_path, monkeypatch):
    for env_text in ("USE_API_KEYS=true\nMULTI_TENANT=false\n", "USE_API_KEYS=true\n"):
        res = _doctor_cli(tmp_path, monkeypatch, env_text)
        assert res.exit_code == 0, res.output
        assert "Ready to upgrade" in res.output
        assert "docker compose pull && docker compose up -d --remove-orphans" in res.output
        # every other host check is reported exactly as before, in the same order
        ids = [ln.split()[1] for ln in res.output.splitlines() if ln.startswith("  ○ ") or ln.startswith("  ✓ ")]
        assert MT_CHECK in ids, res.output
        assert [i for i in ids if i != MT_CHECK] == [
            "volumes.anonymous", "volumes.dangling", "vault.hcl_drift", "env.not_forwarded", "env.container_drift",
            "compose.orphans", "build.stale_jar", "disk.usage", "vault.ai_slots",
        ], res.output


def test_config_multi_tenant_is_an_error_when_the_shell_environment_turns_the_setting_on(tmp_path, monkeypatch):
    # Compose substitutes ${MULTI_TENANT:-false} from the shell too, and the shell wins over `.env`.
    for docker in (True, False):
        for value in MT_ON:
            monkeypatch.setenv("MULTI_TENANT", value)
            r = FakeRunner({}, str(tmp_path), docker=docker)
            res = doc.check_config_multi_tenant(r, {})
            _assert_plain_multi_tenant_error(res)
            assert "shell environment" in res["detail"], res
            # on in the shell is reported even when `.env` turns it off
            res = doc.check_config_multi_tenant(r, {"MULTI_TENANT": "false"})
            _assert_plain_multi_tenant_error(res)
            assert "shell environment" in res["detail"] and ".env file" not in res["detail"], res
    for value in MT_OFF:
        monkeypatch.setenv("MULTI_TENANT", value)
        r = FakeRunner(_datris_env(MULTITENANT="false"), str(tmp_path))
        assert doc.check_config_multi_tenant(r, {})["status"] == "ok", value
    # an off value in the shell with no Docker and no `.env` value is a value: ok, not skip
    monkeypatch.setenv("MULTI_TENANT", "false")
    assert doc.check_config_multi_tenant(FakeRunner({}, str(tmp_path), docker=False), None)["status"] == "ok"


def test_config_multi_tenant_names_where_it_found_the_setting(tmp_path, monkeypatch):
    monkeypatch.delenv("MULTI_TENANT", raising=False)
    res = doc.check_config_multi_tenant(FakeRunner({}, str(tmp_path)), {"MULTI_TENANT": "true"})
    assert "the .env file" in res["detail"] and "shell" not in res["detail"] and "container" not in res["detail"], res
    res = doc.check_config_multi_tenant(FakeRunner(_datris_env(MULTITENANT="true"), str(tmp_path)), {})
    assert "the running datris container" in res["detail"] and ".env file" not in res["detail"], res
    monkeypatch.setenv("MULTI_TENANT", "on")
    res = doc.check_config_multi_tenant(FakeRunner(_datris_env(MULTITENANT="true"), str(tmp_path)), {"MULTI_TENANT": "yes"})
    for where in ("the .env file", "the shell environment", "the running datris container"):
        assert where in res["detail"], res


def test_config_multi_tenant_pre_upgrade_withholds_the_upgrade_command_when_the_shell_turns_it_on(tmp_path, monkeypatch):
    from click.testing import CliRunner
    import cli
    (tmp_path / ".env").write_text("USE_API_KEYS=true\n")
    monkeypatch.setenv("MULTI_TENANT", "true")
    monkeypatch.setattr(doc, "Runner", lambda compose_file=None, project_dir=None: FakeRunner({}, project_dir, docker=False))
    res = CliRunner().invoke(cli.cli, ["doctor", "--pre-upgrade", "--project-dir", str(tmp_path)])
    assert res.exit_code == 2, res.output
    assert "shell environment" in res.output
    assert "Ready to upgrade" not in res.output and "docker compose pull" not in res.output


# 11. docker missing → all host checks skip; skips don't affect the exit code
def test_no_docker_all_host_checks_skip(tmp_path, monkeypatch):
    r = FakeRunner({}, str(tmp_path), docker=False)
    monkeypatch.setattr(doc, "check_mcp_reachable", lambda url, timeout=3: doc.result("mcp.reachable", "ok", "up"))
    rows = doc.run_host_checks(r, "http://localhost:3000/sse")
    # version.update rides along with mcp.reachable in the no-docker branch
    # (plans/stories/doctor-update-check.md Step 3); without a server version it
    # is a skip of its own, not a "docker not on PATH" skip.
    assert "version.update" in [row["id"] for row in rows]
    host_only = [row for row in rows if row["id"] not in ("mcp.reachable", "version.update")]
    assert host_only and all(row["status"] == "skip" for row in host_only)
    # PINNED EDIT (plans/stories/retire-multi-tenant-setting.md): config.multi_tenant
    # is in the no-Docker list; with no env file it is a skip, and it reads `.env`
    # without Docker, so its skip need not say "docker not on PATH".
    assert "config.multi_tenant" in [row["id"] for row in host_only]
    assert all("docker not on PATH" in row["detail"] for row in host_only if row["id"] != "config.multi_tenant")
    report = doc.merge_report({"surface": {"server": "1.28.2"}, "checks": [doc.result("vault.token_ttl", "ok", "fine", surface="server")]}, rows, "1.28.2")
    assert doc.exit_code(report) == 0


# 12. exit codes
def test_exit_codes():
    ok = doc.merge_report({"checks": [doc.result("a", "ok", "")]}, [doc.result("b", "skip", "")], "1")
    warn = doc.merge_report({"checks": [doc.result("a", "warn", "", "fix")]}, [], "1")
    err = doc.merge_report({"checks": [doc.result("a", "ok", "")]}, [doc.result("b", "error", "", "fix")], "1")
    down = doc.merge_report(None, [doc.result("b", "ok", "")], "1", server_error="ConnectionError", datris_url="http://x")
    assert doc.exit_code(ok) == 0
    assert doc.exit_code(warn) == 1
    assert doc.exit_code(err) == 2
    assert doc.exit_code(down, server_unreachable=True) == 3
    assert down["checks"][0]["id"] == "server.reachable" and down["checks"][0]["status"] == "error"


# 13. report shape and pre-upgrade never touching the server
def test_merge_report_shape_and_summary():
    server = {"doctorVersion": 1, "surface": {"server": "1.28.2", "cli": "1.28.2"},
              "checks": [doc.result("vault.token_ttl", "warn", "ttl 28d", "fix", surface="server", ms=12)]}
    report = doc.merge_report(server, [doc.result("volumes.anonymous", "ok", "named")], "1.28.2")
    assert set(report) == {"doctorVersion", "ranAt", "mode", "surface", "summary", "checks"}
    assert report["summary"] == {"ok": 1, "warn": 1, "error": 0, "skip": 0}
    assert report["surface"] == {"cli": "1.28.2", "server": "1.28.2"}
    for c in report["checks"]:
        assert set(c) == {"id", "status", "severity", "detail", "remediation", "surface", "ms"}
    text = doc.render_human(report)
    assert "! vault.token_ttl" in text and "↳ fix" in text
    assert "✓ volumes.anonymous" in text
    assert "1 ok, 1 warn, 0 error, 0 skipped" in text


def test_pre_upgrade_runs_vault_slots_not_server_dependent_checks(tmp_path, monkeypatch):
    r = FakeRunner({}, str(tmp_path))
    called = []
    monkeypatch.setattr(doc, "check_mcp_reachable", lambda *a, **k: called.append("mcp") or doc.result("mcp.reachable", "ok", ""))
    rows = doc.run_host_checks(r, "http://localhost:3000/sse", pre_upgrade=True)
    ids = [row["id"] for row in rows]
    assert "vault.ai_slots" in ids
    # PINNED EDIT (plans/stories/retire-multi-tenant-setting.md): the pre-upgrade list carries config.multi_tenant.
    assert "config.multi_tenant" in ids
    assert "build.stale_jar" not in ids and "mcp.reachable" not in ids
    assert called == []


def test_parse_dotenv_strips_quotes_and_comments(tmp_path):
    p = tmp_path / ".env"
    p.write_text('# comment\nA=1\nB="two words"\nexport C=\'x\'\nbad line\n')
    assert doc.parse_dotenv(str(p)) == {"A": "1", "B": "two words", "C": "x"}


def test_parse_docker_time():
    assert doc._parse_docker_time("2026-09-01T10:00:00.123456789Z") == pytest.approx(1_788_256_800.123456, abs=1)
    assert doc._parse_docker_time("0001-01-01T00:00:00Z") is None


# 14. version.update — disclosed, opt-out update check
#     (plans/stories/doctor-update-check.md). The only check that leaves the
#     machine: one GET to datris.ai carrying version, os and arch.
class _UpdateResp:
    def __init__(self, code=200, body=None, text=None):
        self.status_code = code
        self._body = body
        self.text = text if text is not None else (json.dumps(body) if body is not None else "")

    def json(self):
        if self._body is None:
            raise ValueError("not json")
        return self._body

    def close(self):
        pass


def _no_request(*a, **k):
    raise AssertionError("requests.get must not be called: %r %r" % (a, k))


@pytest.fixture
def update_env(monkeypatch):
    """Process env with no DATRIS_UPDATE_CHECK set."""
    monkeypatch.delenv("DATRIS_UPDATE_CHECK", raising=False)
    return monkeypatch


def test_version_update_constants():
    assert doc.UPDATE_CHECK_ENV == "DATRIS_UPDATE_CHECK"
    assert doc.UPDATE_URL.startswith("https://get.datris.ai/version")


def test_version_update_off_via_process_env(update_env):
    import requests
    update_env.setattr(requests, "get", _no_request)
    for value in ("0", "false", "off", "no", "OFF"):
        update_env.setenv("DATRIS_UPDATE_CHECK", value)
        res = doc.check_version_update({"version": "1.43.0"}, {})
        assert res["id"] == "version.update"
        assert res["status"] == "skip", value
        assert "DATRIS_UPDATE_CHECK=0" in res["detail"]


def test_version_update_off_via_dotenv(update_env):
    import requests
    update_env.setattr(requests, "get", _no_request)
    res = doc.check_version_update({"version": "1.43.0"}, {"DATRIS_UPDATE_CHECK": "0"})
    assert res["status"] == "skip"
    assert "DATRIS_UPDATE_CHECK=0" in res["detail"]

    # process env wins: 1 in the environment overrides 0 in .env
    calls = []
    update_env.setattr(requests, "get", lambda *a, **k: calls.append((a, k)) or _UpdateResp(200, {"latest": "1.43.0"}))
    update_env.setenv("DATRIS_UPDATE_CHECK", "1")
    res = doc.check_version_update({"version": "1.43.0"}, {"DATRIS_UPDATE_CHECK": "0"})
    assert len(calls) == 1
    assert res["status"] == "ok"


def test_version_update_empty_process_env_does_not_override_dotenv(update_env):
    import requests
    update_env.setattr(requests, "get", _no_request)
    update_env.setenv("DATRIS_UPDATE_CHECK", "")
    res = doc.check_version_update({"version": "1.43.0"}, {"DATRIS_UPDATE_CHECK": "0"})
    assert res["status"] == "skip"
    assert "DATRIS_UPDATE_CHECK=0" in res["detail"]


def test_version_update_skips_without_server_version(update_env):
    import requests
    update_env.setattr(requests, "get", _no_request)
    res = doc.check_version_update(None, {})
    assert res["id"] == "version.update"
    assert res["status"] == "skip"
    assert "nothing sent" in res["detail"]


def test_version_update_network_failure_is_skip_not_error(update_env):
    import requests

    def raiser(exc):
        def get(*a, **k):
            raise exc
        return get

    fakes = [
        raiser(requests.ConnectionError("no route")),
        raiser(requests.Timeout("3s")),
        lambda *a, **k: _UpdateResp(500, None, text="oops"),
        lambda *a, **k: _UpdateResp(200, None, text="<html>not json</html>"),
        lambda *a, **k: _UpdateResp(200, {"unexpected": "shape"}),
        lambda *a, **k: _UpdateResp(200, {"latest": "not-a-version"}),
    ]
    for fake in fakes:
        update_env.setattr(requests, "get", fake)
        res = doc.check_version_update({"version": "1.43.0"}, {})
        assert res["id"] == "version.update"
        assert res["status"] == "skip", res
        assert res["status"] != "error"
        report = doc.merge_report({"checks": []}, [res], "1.43.0")
        assert doc.exit_code(report) == 0
    # the unreachable wording from the story
    update_env.setattr(requests, "get", fakes[0])
    assert "could not reach datris.ai" in doc.check_version_update({"version": "1.43.0"}, {})["detail"]


def test_version_update_reports_newer(update_env):
    import requests
    update_env.setattr(requests, "get", lambda *a, **k: _UpdateResp(200, {"latest": "1.44.0"}))
    res = doc.check_version_update({"version": "1.43.0"}, {})
    assert res["id"] == "version.update"
    assert res["status"] == "warn"
    assert "1.44.0" in res["detail"] and "1.43.0" in res["detail"]
    assert "docker compose pull" in res["remediation"]
    assert "datris doctor --pre-upgrade" in res["remediation"]

    for latest in ("1.43.0", "1.42.9"):
        update_env.setattr(requests, "get", lambda *a, _l=latest, **k: _UpdateResp(200, {"latest": _l}))
        res = doc.check_version_update({"version": "1.43.0"}, {})
        assert res["status"] == "ok", latest
        assert "1.43.0" in res["detail"]

    # integer-tuple comparison, not string: 1.10.0 is newer than 1.9.0
    update_env.setattr(requests, "get", lambda *a, **k: _UpdateResp(200, {"latest": "1.10.0"}))
    assert doc.check_version_update({"version": "1.9.0"}, {})["status"] == "warn"
    # a suffix on the running version is ignored
    update_env.setattr(requests, "get", lambda *a, **k: _UpdateResp(200, {"latest": "1.43.0"}))
    assert doc.check_version_update({"version": "1.43.0-SNAPSHOT"}, {})["status"] == "ok"


def test_version_update_sends_only_version_os_arch(update_env):
    import platform
    import requests
    calls = []

    def get(*a, **k):
        calls.append((a, k))
        return _UpdateResp(200, {"latest": "1.43.0"})

    update_env.setattr(requests, "get", get)
    update_env.setenv("DATRIS_API_KEY", "should-never-be-sent")
    doc.check_version_update({"version": "1.43.0"}, {"DATRIS_API_KEY": "nor-this"})
    assert len(calls) == 1, "exactly one request"
    args, kwargs = calls[0]
    url = args[0] if args else kwargs.get("url")
    assert url == doc.UPDATE_URL
    params = kwargs.get("params") or {}
    assert set(params) == {"version", "os", "arch"}
    assert params["version"] == "1.43.0"
    assert params["os"] == platform.system().lower()
    assert params["arch"] == platform.machine().lower()
    headers = kwargs.get("headers") or {}
    assert set(headers) == {"User-Agent"}, headers
    assert headers["User-Agent"].startswith("datris-doctor/")
    assert not any(h.lower() == "x-api-key" for h in headers)
    assert "should-never-be-sent" not in json.dumps(kwargs, default=str)
    assert "nor-this" not in json.dumps(kwargs, default=str)
    assert not any(k in kwargs for k in ("cookies", "data", "json", "auth"))
    assert kwargs.get("timeout") is not None and kwargs["timeout"] <= 3


def test_pre_upgrade_makes_no_update_request(tmp_path, monkeypatch):
    import requests
    r = FakeRunner({}, str(tmp_path))
    called = []
    monkeypatch.setattr(doc, "check_mcp_reachable", lambda *a, **k: doc.result("mcp.reachable", "ok", ""))
    monkeypatch.setattr(doc, "check_version_update", lambda *a, **k: called.append("update") or doc.result("version.update", "ok", ""))
    monkeypatch.setattr(requests, "get", _no_request)
    rows = doc.run_host_checks(r, "http://localhost:3000/sse", version_info={"version": "1.43.0"}, pre_upgrade=True, dotenv={})
    assert "version.update" not in [row["id"] for row in rows]
    assert called == []
    # same for the no-docker pre-upgrade branch
    r = FakeRunner({}, str(tmp_path), docker=False)
    rows = doc.run_host_checks(r, "http://localhost:3000/sse", version_info={"version": "1.43.0"}, pre_upgrade=True, dotenv={})
    assert "version.update" not in [row["id"] for row in rows]
    assert called == []


def test_full_mode_runs_version_update_with_dotenv(tmp_path, monkeypatch):
    r = FakeRunner({}, str(tmp_path))
    seen = []
    monkeypatch.setattr(doc, "check_mcp_reachable", lambda *a, **k: doc.result("mcp.reachable", "ok", ""))

    def fake_update(version_info, env, *a, **k):
        seen.append((version_info, env))
        return doc.result("version.update", "ok", "up to date (1.43.0)")

    monkeypatch.setattr(doc, "check_version_update", fake_update)
    vi = {"version": "1.43.0"}
    dotenv = {"DATRIS_UPDATE_CHECK": "0"}
    rows = doc.run_host_checks(r, "http://localhost:3000/sse", version_info=vi, dotenv=dotenv)
    ids = [row["id"] for row in rows]
    assert "version.update" in ids
    assert ids.index("version.update") > ids.index("mcp.reachable")
    assert seen == [(vi, dotenv)]


# multi-env story 2b: the (versions) suffix names the environment label.
def test_render_human_shows_environment_label():
    server = {"doctorVersion": 1, "surface": {"server": "1.50.0"},
              "checks": [doc.result("env.label", "ok", "qa", surface="server")]}
    labelled = doc.merge_report(server, [], "1.50.0",
                                version_info={"version": "1.50.0", "environmentLabel": "qa"})
    assert "qa" in labelled["surface"].values()
    suffix = doc.render_human(labelled).splitlines()[-1]
    assert "env qa" in suffix, suffix
    # No label (or an older server): suffix and surface exactly as before.
    plain = doc.merge_report(server, [], "1.50.0", version_info={"version": "1.50.0"})
    assert plain["surface"] == {"cli": "1.50.0", "server": "1.50.0"}
    assert "env " not in doc.render_human(plain).splitlines()[-1]


# plans/stories/server-exits-nonzero-on-failed-startup.md: when the server is
# unreachable, doctor names the datris container's state (exited with its
# code, or restarting); a startup 503 is a server.reachable error, not
# "Upgrade the server".

DOCTOR_URL = "http://localhost:8080"
TODAY_REMEDIATION = "docker compose ps datris   # then `docker compose logs datris`; set DATRIS_URL if the server is elsewhere"


class ContainerStateRunner(FakeRunner):
    """FakeRunner that answers `docker inspect -f '{{.State.Status}} ...' datris`
    with `state` (e.g. "exited 1 0"); every other command as FakeRunner."""

    def __init__(self, state, project_dir, docker=True):
        super().__init__({}, project_dir, docker=docker)
        self.state = state

    def run(self, args, timeout=60, input_text=None):
        key = " ".join(args)
        if self.docker and args[:2] == ["docker", "inspect"] and "State.Status" in key and args[-1] == "datris":
            self.calls.append(key)
            return 0, self.state + "\n", ""
        return super().run(args, timeout=timeout, input_text=input_text)


class _Resp:
    def __init__(self, status_code, text):
        self.status_code = status_code
        self.text = text

    def json(self):
        return json.loads(self.text)


def _full_doctor(tmp_path, monkeypatch, runner_factory, get):
    """`datris doctor --json` with no network: requests.get is `get`, the host
    runner comes from `runner_factory(project_dir)`. Returns the report."""
    return _full_doctor_with_code(tmp_path, monkeypatch, runner_factory, get)[0]


def _full_doctor_with_code(tmp_path, monkeypatch, runner_factory, get, url=DOCTOR_URL):
    """As _full_doctor, against `url`; returns (report, CLI exit code)."""
    from click.testing import CliRunner
    import requests
    import cli
    monkeypatch.setenv("DATRIS_UPDATE_CHECK", "0")
    monkeypatch.setenv("DATRIS_URL", url)
    monkeypatch.setattr(doc, "check_mcp_reachable", lambda *a, **k: doc.result("mcp.reachable", "ok", ""))
    monkeypatch.setattr(doc, "check_version_update", lambda *a, **k: doc.result("version.update", "skip", "off"))
    monkeypatch.setattr(doc, "Runner", lambda compose_file=None, project_dir=None: runner_factory(project_dir))
    monkeypatch.setattr(requests, "get", get)
    (tmp_path / ".env").write_text("USE_API_KEYS=true\n")
    res = CliRunner().invoke(cli.cli, ["doctor", "--json", "--project-dir", str(tmp_path)])
    start = res.output.index("{")
    return json.loads(res.output[start:]), res.exit_code


def _refused(*a, **k):
    import requests
    raise requests.ConnectionError("connection refused")


def _row(report, check_id):
    rows = [c for c in report["checks"] if c["id"] == check_id]
    assert len(rows) == 1, [c["id"] for c in report["checks"]]
    return rows[0]


def test_unreachable_server_names_the_exited_container_and_its_exit_code(tmp_path, monkeypatch):
    report = _full_doctor(tmp_path, monkeypatch, lambda d: ContainerStateRunner("exited 1 0", d), _refused)
    row = _row(report, "server.reachable")
    assert row["status"] == "error"
    assert "exited with code 1" in row["detail"], row
    assert "docker compose logs datris" in row["remediation"], row


def test_unreachable_server_names_a_restarting_container_and_its_restart_count(tmp_path, monkeypatch):
    report = _full_doctor(tmp_path, monkeypatch, lambda d: ContainerStateRunner("restarting 1 7", d), _refused)
    row = _row(report, "server.reachable")
    assert row["status"] == "error"
    assert "restarting" in row["detail"], row
    assert "7" in row["detail"], row
    assert "docker compose logs datris" in row["remediation"], row


def test_unreachable_server_without_docker_keeps_todays_message(tmp_path, monkeypatch):
    runners = []

    def factory(d):
        r = ContainerStateRunner("exited 1 0", d, docker=False)
        runners.append(r)
        return r

    report = _full_doctor(tmp_path, monkeypatch, factory, _refused)
    row = _row(report, "server.reachable")
    assert row["status"] == "error"
    assert row["detail"] == f"Datris server at {DOCTOR_URL} unreachable (ConnectionError: connection refused); server-side checks skipped", row
    assert row["remediation"] == TODAY_REMEDIATION
    assert not any(c.startswith("docker") for r in runners for c in r.calls)


def test_a_startup_503_from_the_doctor_endpoint_is_server_reachable_not_server_doctor(tmp_path, monkeypatch):
    for body in ('{"error":"Server is starting"}', '{"error":"Server failed to start"}'):
        def get(url, *a, **k):
            return _Resp(503, body)

        report, code = _full_doctor_with_code(tmp_path, monkeypatch, lambda d: ContainerStateRunner("running 0 0", d), get)
        # Server-side checks were skipped: exit 3, as for an unreachable server.
        assert code == 3, (body, code)
        assert "serverChecksSkipped" not in report, report
        ids = [c["id"] for c in report["checks"]]
        assert "server.doctor" not in ids, report["checks"]
        row = _row(report, "server.reachable")
        assert row["status"] == "error", row
        assert "Upgrade the server" not in row["remediation"], row
        word = "starting" if "starting" in body else "failed to start"
        assert word in (row["detail"] + " " + row["remediation"]).lower(), row


# Review follow-ups (7b9c1366): the local container is named only for a local
# DATRIS_URL; a running container that has restarted is named; a container
# docker does not know, or output it cannot read, keeps today's message.

def _todays_detail(url=DOCTOR_URL):
    return f"Datris server at {url} unreachable (ConnectionError: connection refused); server-side checks skipped"


def test_a_remote_datris_url_never_names_the_local_container(tmp_path, monkeypatch):
    url = "https://datris.remote.example"
    runners = []

    def factory(d):
        r = ContainerStateRunner("exited 1 0", d)
        runners.append(r)
        return r

    report, code = _full_doctor_with_code(tmp_path, monkeypatch, factory, _refused, url=url)
    row = _row(report, "server.reachable")
    assert row["detail"] == _todays_detail(url), row
    assert row["remediation"] == TODAY_REMEDIATION
    assert code == 3
    assert not any("State.Status" in c for r in runners for c in r.calls)


def test_local_urls_name_the_local_container():
    for url in ("http://localhost:8080", "http://127.0.0.1:8080", "http://[::1]:8080", "http://host.docker.internal:8080",
                "http://LOCALHOST"):
        assert doc.is_local_url(url), url
    for url in ("https://datris.remote.example", "http://10.0.0.5:8080", "http://localhost.example.com", "", "not a url"):
        assert not doc.is_local_url(url), url


def test_unreachable_server_names_a_running_container_that_has_restarted(tmp_path, monkeypatch):
    report = _full_doctor(tmp_path, monkeypatch, lambda d: ContainerStateRunner("running 0 4", d), _refused)
    row = _row(report, "server.reachable")
    assert "running but has restarted 4 times" in row["detail"], row
    assert "exit code 0" not in row["detail"], row
    assert "docker compose logs datris" in row["remediation"], row
    assert doc.datris_container_state(ContainerStateRunner("running 1 4", ".")) == \
        "the datris container is running but has restarted 4 times, last exit code 1: startup may be failing"


def test_one_restart_is_singular():
    assert doc.datris_container_state(ContainerStateRunner("running 1 1", ".")) == \
        "the datris container is running but has restarted 1 time, last exit code 1: startup may be failing"
    assert doc.datris_container_state(ContainerStateRunner("restarting 1 1", ".")) == \
        "the datris container is restarting (1 restart, last exit code 1): startup is failing"


def test_a_running_container_that_never_restarted_keeps_todays_message(tmp_path, monkeypatch):
    report = _full_doctor(tmp_path, monkeypatch, lambda d: ContainerStateRunner("running 0 0", d), _refused)
    assert _row(report, "server.reachable")["detail"] == _todays_detail()


class _InspectRunner(FakeRunner):
    """docker inspect of the datris container answers (rc, out)."""

    def __init__(self, rc, out, project_dir):
        super().__init__({}, project_dir)
        self.answer = (rc, out, "")

    def run(self, args, timeout=60, input_text=None):
        if args[:2] == ["docker", "inspect"] and "State.Status" in " ".join(args):
            self.calls.append(" ".join(args))
            return self.answer
        return super().run(args, timeout=timeout, input_text=input_text)


def test_no_such_container_keeps_todays_message(tmp_path, monkeypatch):
    r = _InspectRunner(1, "", str(tmp_path))
    assert doc.datris_container_state(r) is None
    report = _full_doctor(tmp_path, monkeypatch, lambda d: _InspectRunner(1, "", d), _refused)
    assert _row(report, "server.reachable")["detail"] == _todays_detail()


def test_malformed_inspect_output_keeps_todays_message(tmp_path, monkeypatch):
    for out in ("", "exited", "exited 1", "exited 1 0 extra", "<no value>"):
        assert doc.datris_container_state(_InspectRunner(0, out, str(tmp_path))) is None, out
    report = _full_doctor(tmp_path, monkeypatch, lambda d: _InspectRunner(0, "garbage\n", d), _refused)
    assert _row(report, "server.reachable")["detail"] == _todays_detail()
