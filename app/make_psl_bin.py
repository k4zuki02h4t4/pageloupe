#!/usr/bin/env python3
"""Compiles the Public Suffix List into the compact binary form
the app bundles at app/src/main/assets/psl.bin.

Source: https://publicsuffix.org/list/public_suffix_list.dat
(MPL-2.0; the version and commit of the source are recorded in
docs/dependencies.md whenever the bundled copy is refreshed).
The .dat is NOT bundled: this script reads it from a path given
on the command line and writes psl.bin next to the assets.

Format (all integers big-endian):
  magic "PSL1"
  three sections in order: exact rules, wildcard suffixes,
  exception rules. Each section: u32 count, then per entry a
  u16 byte length followed by the entry's UTF-8 bytes. Entries
  are sorted, so the output is a deterministic function of the
  input. Wildcard entries are stored without the "*." prefix,
  exception entries without the "!" prefix.

Two normalizations happen here, both because the app only ever
compares against hosts as WebView reports them:
- A rule line is read up to its first whitespace (the .dat
  format's own rule; trailing annotations are not part of the
  rule).
- Every label is IDNA-encoded to its ASCII (punycode) form.
  The .dat carries IDN rules in Unicode, but a host reaching
  the app is already punycode, so a Unicode entry could never
  match (review SEN-16 / SEC-8). Pure-ASCII labels pass
  through the codec unchanged.
"""
import struct
import sys

def to_ascii(rule: str) -> str:
    return ".".join(
        label.encode("idna").decode("ascii") for label in rule.split(".")
    )

def main() -> None:
    src, dst = sys.argv[1], sys.argv[2]
    exact, wildcard, exception = set(), set(), set()
    for raw in open(src, encoding="utf-8"):
        line = raw.strip()
        if not line or line.startswith("//"):
            continue
        token = line.split()[0]
        if token.startswith("*."):
            wildcard.add(to_ascii(token[2:]))
        elif token.startswith("!"):
            exception.add(to_ascii(token[1:]))
        else:
            exact.add(to_ascii(token))
    out = bytearray(b"PSL1")
    for section in (exact, wildcard, exception):
        entries = sorted(section)
        out += struct.pack(">I", len(entries))
        for entry in entries:
            data = entry.encode("utf-8")
            out += struct.pack(">H", len(data))
            out += data
    with open(dst, "wb") as f:
        f.write(out)
    print(f"exact={len(exact)} wildcard={len(wildcard)} "
          f"exception={len(exception)} bytes={len(out)}")

if __name__ == "__main__":
    main()
