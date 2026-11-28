"""Story: Destination types: applying types to a pipeline that also writes an
object store is refused with a reason
(plans/stories/dest-types-apply-with-object-store.md).

The server refuses on-demand typing for a pipeline that writes a database
table and an object store (propose: eligible false, reason
shared-with-object-store; apply: 400). The get_dest_types and
apply_dest_types descriptions say so, so an agent does not offer it."""
import os
import sys

sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))

import server  # noqa: E402

CLAUSE = "not available when the pipeline also writes an object store"


def _tool(name):
    for t in server._base_tools():
        if t.name == name:
            return t
    raise AssertionError(f"tool {name} not in _base_tools()")


def _normalised(text):
    return " ".join(text.lower().split())


def test_get_dest_types_and_apply_dest_types_descriptions_say_typing_is_not_available_with_an_object_store():
    for name in ("get_dest_types", "apply_dest_types"):
        desc = _normalised(_tool(name).description)
        assert CLAUSE in desc, f"{name} description lacks '{CLAUSE}': {desc}"
