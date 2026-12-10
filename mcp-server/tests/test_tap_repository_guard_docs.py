"""plans/stories/tap-repository-script-guard-enforced.md: the docs half.

Owner ruling 2026-12-08: a scheduled run of a tap whose script is stored in a
code repository outside the tap script area (under neither the current nor a
recorded earlier path prefix, or in a `pipelines/` folder) FAILS with a
message naming the fix; the daily server-log warning is removed (D4). The
docs stop saying "next release", "in this release" and "before upgrading" for
this rule and say, in the present tense, that the scheduled run fails.

Pages: docs/doctor.mdx (the `tap.references` row), docs/api-keys.mdx (the
"Every caller" row of the script reference rule), docs/taps.mdx (the script
references paragraph), docs/api-reference/taps-api.mdx (**Script references
and secrets.**), docs/tap-github-storage.mdx (the paragraph on a tap whose
script sits outside the tap script area).

D6: the released v1.66.0 entries (docs/changelog.mdx, release-notes.md) stay.
The `notOwnScript` "later release" wording is not this story's.
"""
import glob
import os
import re

REPO_ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
DOCS = os.path.join(REPO_ROOT, "docs")

STALE = ("next release", "in this release", "before upgrading")


def _read(*parts):
    with open(os.path.join(DOCS, *parts), encoding="utf-8") as f:
        return f.read()


def _one(items, what):
    assert len(items) == 1, "%s: expected exactly one, got %d" % (what, len(items))
    return items[0]


def _doctor_row():
    rows = [line for line in _read("doctor.mdx").splitlines() if line.startswith("| `tap.references`")]
    return _one(rows, "doctor.mdx tap.references row")


def _api_keys_row():
    rows = [
        line
        for line in _read("api-keys.mdx").splitlines()
        if line.startswith("| Every caller") and "outside the tap script area" in line
    ]
    return _one(rows, "api-keys.mdx script-area row")


def _paragraphs(text):
    return [p for p in re.split(r"\n\s*\n", text) if p.strip()]


def _taps_paragraph():
    return _one(
        [p for p in _paragraphs(_read("taps.mdx")) if "Every caller's script reference must be a tap script" in p],
        "taps.mdx script references paragraph",
    )


def _taps_api_paragraph():
    return _one(
        [p for p in _paragraphs(_read("api-reference", "taps-api.mdx")) if p.startswith("**Script references and secrets.**")],
        "taps-api.mdx Script references and secrets paragraph",
    )


def _github_storage_paragraph():
    return _one(
        [
            p
            for p in _paragraphs(_read("tap-github-storage.mdx"))
            if "outside the tap script area" in p and "datris doctor" in p
        ],
        "tap-github-storage.mdx outside-the-area paragraph",
    )


def _doctor_outside_clause():
    """The outside-the-area part of the tap.references row: from the first
    mention of the tap script area to the secret rule that follows it."""
    row = _doctor_row()
    start = row.index("outside the tap script area")
    end = row.find("a tap whose owner is limited", start)
    return row[start:end if end > 0 else len(row)]


PAGES = {
    "doctor.mdx tap.references (outside-area part)": _doctor_outside_clause,
    "api-keys.mdx": _api_keys_row,
    "taps.mdx": _taps_paragraph,
    "api-reference/taps-api.mdx": _taps_api_paragraph,
    "tap-github-storage.mdx": _github_storage_paragraph,
}

# a sentence or clause saying a scheduled run (or the schedule) of such a tap fails
SCHEDULED_FAILS = re.compile(
    r"(scheduled run|schedule)[^.;|]{0,200}\bfail|fail[^.;|]{0,40}(on its|on the|its) schedule", re.IGNORECASE
)


def test_rule_text_has_no_next_release_in_this_release_or_before_upgrading():
    for page, read in PAGES.items():
        text = read().lower()
        for stale in STALE:
            assert stale not in text, "%s still says '%s'" % (page, stale)


def test_rule_text_says_the_scheduled_run_of_a_repository_tap_fails():
    for page, read in PAGES.items():
        text = read()
        assert "code repository" in text.lower(), page
        # a clause naming the code repository (or every caller's tap) whose scheduled run fails
        clauses = re.split(r"(?<=[.;])\s+", text)
        assert any(SCHEDULED_FAILS.search(c) for c in clauses), "%s: no present-tense sentence saying the scheduled run fails" % page
        assert not re.search(r"still runs on its schedule|schedule still runs|still runs in this release", text, re.IGNORECASE), page


def test_no_daily_warning_is_promised_for_this_rule():
    for page, read in PAGES.items():
        text = read().lower()
        assert "warns about it once a day" not in text, page
        assert "warning in the server log once a day" not in text, page
        assert "server log warns" not in text, page


def test_no_next_release_sentence_for_this_rule_remains_in_any_mdx():
    """Across docs/**/*.mdx except the released changelog (D6): no sentence
    saying "next release" about the script area or a scheduled run."""
    offenders = []
    for path in glob.glob(os.path.join(DOCS, "**", "*.mdx"), recursive=True):
        if os.path.basename(path) == "changelog.mdx":
            continue
        with open(path, encoding="utf-8") as f:
            text = f.read()
        for sentence in re.split(r"(?<=[.;|])\s+", text):
            s = sentence.lower()
            if "next release" in s and (
                "script area" in s or "scheduled run" in s or "schedule" in s or "outside the area" in s
            ):
                offenders.append("%s: %s" % (os.path.relpath(path, REPO_ROOT), sentence.strip()[:160]))
    assert not offenders, "\n".join(offenders)


def test_pin_released_v1_66_0_entries_stay():
    """D6, passes today and after: the released entries are the record of v1.66.0."""
    assert "The next release stops them" in _read("changelog.mdx")
    # The v1.66.0 notes sit at the root until the next release archives them.
    archived = os.path.join(REPO_ROOT, "release-notes", "v1.66.0.md")
    path = archived if os.path.exists(archived) else os.path.join(REPO_ROOT, "release-notes.md")
    with open(path, encoding="utf-8") as f:
        assert "The next release stops them" in f.read()


def test_pin_both_remedies_stay_documented():
    """Passes today and after: the storage move and the earlier prefix stay the remedies."""
    for page, text in (
        ("doctor.mdx tap.references row", _doctor_row()),
        ("taps.mdx", _taps_paragraph()),
        ("tap-github-storage.mdx", _github_storage_paragraph()),
    ):
        assert "built-in storage and back" in text, page
        assert "earlier" in text and "prefix" in text, page
