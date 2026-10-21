# SPDX-License-Identifier: AGPL-3.0-or-later OR LicenseRef-Inventzia-Commercial
# Copyright (c) 2013-2026 Magrino Bini, Paola Apruzzese, Inventzia Science and Technology Ltd.
"""Every generated Python binding must import, and every schema must be safe to generate from.

Why this exists. Adding `orderflow/execution.yaml` produced Python that was a syntax error:
`generate_python.py` emits a field description as `\"\"\"{desc}\"\"\"` after `.strip().rstrip(".")`,
so a description ending in a double quote closes the docstring with four quotes in a row and the
module cannot be parsed. Nothing caught it. `regen.sh` printed success, `regen.sh --check` passed
because it diffs generated output against freshly generated output and both were broken
identically, and the 69-test Java suite was unaffected because javadoc has no such rule. Only the
installed-wheel acceptance test failed, three minutes into the slow suite, with a SyntaxError
raised from inside a subprocess.

Two guards, deliberately at different levels. The import test catches any future way the generator
can emit unparseable Python. The description lint catches this specific cause at the schema level,
where the message can name the field and say what to change.
"""
from __future__ import annotations

import importlib
import sys
from pathlib import Path

import pytest
import yaml

_ROOT = Path(__file__).resolve().parent.parent
_SRC = _ROOT / "src"
_SCHEMAS = _ROOT / "schemas"
_GENERATED = _SRC / "inventzia" / "pulse" / "finance" / "schemas"


def _generated_modules() -> list[str]:
    """Dotted names of every generated binding, found by file rather than by `pkgutil`.

    `pkgutil.walk_packages` does not descend into a PEP 420 namespace subpackage that has no
    `__init__.py`, which is exactly how `schemas/orderflow/` is laid out, so a walk-based
    discovery silently skipped the one module that was broken. Walking files cannot miss one.
    """
    return sorted(
        ".".join(f.relative_to(_SRC).with_suffix("").parts)
        for f in _GENERATED.rglob("*.py")
        if "__pycache__" not in f.parts and f.name != "__init__.py"
    )


def test_there_are_generated_modules_to_check():
    # Guards the guard: an empty discovery would make both tests below vacuously pass.
    mods = _generated_modules()
    assert mods, f"no generated bindings found under {_GENERATED}"
    assert any(m.endswith(".provider") for m in mods), mods


@pytest.mark.parametrize("module", _generated_modules())
def test_every_generated_module_imports(module):
    # Bytecode writing is suppressed so importing does not litter the source tree with
    # __pycache__ directories: `regen.sh --check` compares the generated directory against a
    # freshly generated one, and a stray cache there reads as a mismatch.
    sys.path.insert(0, str(_SRC))
    previous = sys.dont_write_bytecode
    sys.dont_write_bytecode = True
    try:
        importlib.import_module(module)
    finally:
        sys.dont_write_bytecode = previous
        sys.path.remove(str(_SRC))


def _schema_files() -> list[Path]:
    # rglob, matching both generators, so a grouped schema is covered like a flat one.
    return sorted(_SCHEMAS.rglob("*.yaml"))


@pytest.mark.parametrize("schema_file", _schema_files(), ids=lambda p: p.name)
def test_no_description_ends_in_a_quote(schema_file):
    """The exact condition that breaks `generate_python.py`, checked where it can be fixed.

    The generator applies `.strip().rstrip(".")` and wraps the result in triple quotes, so a
    trailing double quote survives even behind a full stop and collides with the closing
    delimiter. Rephrase so the sentence does not end on a quoted phrase.
    """
    doc = yaml.safe_load(schema_file.read_text())
    offenders = []

    descriptions = [("<top-level>", doc.get("description"))]
    descriptions += [(n, p.get("description")) for n, p in (doc.get("properties") or {}).items()]

    for name, desc in descriptions:
        if desc and desc.strip().rstrip(".").endswith('"'):
            offenders.append(name)

    assert not offenders, (
        f"{schema_file.name}: description(s) ending in a double quote would generate "
        f"unparseable Python (four quotes closing a docstring): {offenders}"
    )
