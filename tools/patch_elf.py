"""Patch Termux-built proot ELFs so they load libs from their own dir.

- DT_RUNPATH "/data/data/com.termux/files/usr/lib" -> "$ORIGIN"
- DT_NEEDED  "libtalloc.so.2"                      -> "libtalloc.so"
Only rewrites strings in place (same or shorter, NUL padded), so no offsets move.
Usage: python patch_elf.py <in> <out>
"""
import sys

REPLACEMENTS = [
    (b"/data/data/com.termux/files/usr/lib\0", b"$ORIGIN\0"),
    (b"libtalloc.so.2\0", b"libtalloc.so\0"),
]


def patch(data: bytes) -> bytes:
    assert data[:4] == b"\x7fELF", "not an ELF file"
    out = bytearray(data)
    for old, new in REPLACEMENTS:
        assert len(new) <= len(old)
        idx = out.find(old)
        while idx != -1:
            # must start a string (previous byte NUL) so we never clobber a suffix-shared string
            if idx == 0 or out[idx - 1] == 0:
                out[idx : idx + len(old)] = new.ljust(len(old), b"\0")
            idx = out.find(old, idx + 1)
    return bytes(out)


if __name__ == "__main__":
    src, dst = sys.argv[1], sys.argv[2]
    with open(src, "rb") as f:
        data = f.read()
    with open(dst, "wb") as f:
        f.write(patch(data))
