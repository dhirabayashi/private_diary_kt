#!/usr/bin/env python3
"""Rebuilds server/src/main/resources/passwords/common.txt.deflate (ASVS 5.0 6.2.4, 6.2.12).

Passwords that `diary passwd` (and the password change) refuse: the ones of at least 12 characters
(the minimum, PLAN.md 2.4) among the most common and the most breached passwords, lower-cased,
sorted, one per line, compressed as raw DEFLATE (read back with lib/zip's Inflater).

Sources, from SecLists (MIT licence, see NOTICE next to the list) at a fixed commit:
  - Pwdb_top-1000000.txt: the top million of the breached-password database
  - xato-net-10-million-passwords-1000000.txt: the top million of a 10-million-password leak sample
  - 100k-most-used-passwords-NCSC.txt: the UK NCSC's list from Have I Been Pwned

Run from the repository root: python3 tools/passwords/make-list.py
"""
import os, sys, urllib.request, zlib

COMMIT = "91d72945791b7f544a88b0a2a96f702fcc9abe79"
BASE = f"https://raw.githubusercontent.com/danielmiessler/SecLists/{COMMIT}/Passwords/Common-Credentials/"
FILES = ["Pwdb_top-1000000.txt", "xato-net-10-million-passwords-1000000.txt", "100k-most-used-passwords-NCSC.txt"]
MIN_LENGTH = 12
OUT = "server/src/main/resources/passwords/common.txt.deflate"

words = set()
for name in FILES:
    with urllib.request.urlopen(BASE + name) as r:
        for line in r.read().decode("utf-8", errors="replace").splitlines():
            # Only what the policy would otherwise let through: long enough, no control characters.
            if len(line) >= MIN_LENGTH and "�" not in line and all(ord(c) >= 0x20 and ord(c) != 0x7F for c in line):
                words.add(line.lower())
data = ("\n".join(sorted(words)) + "\n").encode("utf-8")
c = zlib.compressobj(9, zlib.DEFLATED, -15)
packed = c.compress(data) + c.flush()
with open(OUT, "wb") as f:
    f.write(packed)
print(f"{len(words)} passwords, {len(data)} bytes, {len(packed)} compressed: {OUT}", file=sys.stderr)
