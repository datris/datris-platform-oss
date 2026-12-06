"""Story: remove the multi-tenant code paths left behind by the retired setting
(plans/stories/retire-multi-tenant-dead-code.md), Part 2, UI.

The UI no longer reads the multi-tenant ("trial") flag from GET /api/v1/version.
The server keeps returning "multiTenant": "false" for outside readers; the UI
just stops looking at it, and the screens it guarded show what a default
install already sees. Fails until Part 2 is done.

configuration.component.ts also has an `isTrial` taken from the environment
name (`trial-` prefix), not from the version flag; it is not checked here."""
import os
import re

import pytest

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
UI_SRC = os.path.join(ROOT, "ui", "src")


def _ui_sources():
    for dirpath, _dirs, files in os.walk(UI_SRC):
        for name in files:
            if name.endswith((".ts", ".html")) and not name.endswith(".spec.ts"):
                yield os.path.join(dirpath, name)


def _hits(pattern, paths):
    out = []
    for path in paths:
        with open(path, encoding="utf-8") as f:
            for i, line in enumerate(f, 1):
                if re.search(pattern, line):
                    out.append("%s:%d: %s" % (os.path.relpath(path, ROOT), i, line.strip()))
    return out


def test_no_ui_source_reads_the_multi_tenant_flag():
    found = _hits(r"\bmultiTenant\b", _ui_sources())
    assert not found, "the UI still reads the multi-tenant flag:\n" + "\n".join(found)


@pytest.mark.parametrize(
    "component",
    [
        "app/app.component",
        "app/secrets/secrets.component",
        "app/search/search.component",
        "app/pipeline-create/pipeline-create.component",
    ],
)
def test_the_trial_flag_and_the_template_branches_it_guarded_are_gone(component):
    paths = [os.path.join(UI_SRC, component + ext) for ext in (".ts", ".html")]
    found = _hits(r"\bisTrial\b", [p for p in paths if os.path.exists(p)])
    assert not found, "the version-response trial flag is still used:\n" + "\n".join(found)
