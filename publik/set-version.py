#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Sets the app's version where Spotless keeps it.

    python3 -I publik/set-version.py <from> <to>

Used by release.sh (a publik-only version such as 1.0.4-rc.5.1 on
fjenn/spotless's 1.0.4-rc.5, or 1.0.5+publik.1 on 1.0.5) and by sync.sh (back to fjenn/spotless's version
before merging a new release of it). Run from the repository root.
"""
import sys


def swap(path: str, before: str, after: str, every: bool = False) -> None:
    with open(path, encoding="utf-8") as f:
        text = f.read()
    if before not in text:
        sys.exit(f"set-version: {path} has no {before!r}")
    with open(path, "w", encoding="utf-8") as f:
        f.write(text.replace(before, after) if every else text.replace(before, after, 1))


def main() -> None:
    old, new = sys.argv[1], sys.argv[2]
    swap("Cargo.toml", f'version = "{old}"', f'version = "{new}"')
    swap("src-tauri/tauri.conf.json", f'"version": "{old}"', f'"version": "{new}"')
    # The workspace crates in the lock file carry the workspace version; crates from a
    # registry or git (they have a `source`) may share the number and keep it.
    with open("Cargo.lock", encoding="utf-8") as f:
        blocks = f.read().split("[[package]]")
    hits = 0
    for i, b in enumerate(blocks[1:], 1):
        if "\nsource = " not in b and f'\nversion = "{old}"\n' in b:
            blocks[i] = b.replace(f'\nversion = "{old}"\n', f'\nversion = "{new}"\n', 1)
            hits += 1
    if not hits:
        sys.exit(f"set-version: Cargo.lock has no workspace crate at {old!r}")
    with open("Cargo.lock", "w", encoding="utf-8") as f:
        f.write("[[package]]".join(blocks))


if __name__ == "__main__":
    main()
