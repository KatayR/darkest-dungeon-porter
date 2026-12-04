#!/usr/bin/env python3
"""Extracts files from a Debian .deb on Windows.

Windows' tar cannot create the symlinks a .deb holds (it fails with "Invalid argument" on
libstdc++.so.6, which links to libstdc++.so.6.0.30). This reads the ar archive and its
data.tar.xz itself and writes every requested path with the linked file's real contents.

Usage: extract-deb.py PACKAGE.deb DEST PATH...   (PATHs are relative to /, e.g. usr/lib/...)
"""
import lzma
import os
import posixpath
import sys
import tarfile


def ar_members(data):
    """Yields (name, bytes) for each member of an ar archive (the .deb is one)."""
    if not data.startswith(b"!<arch>\n"):
        raise SystemExit("not an ar archive")
    pos = 8
    while pos + 60 <= len(data):
        header = data[pos:pos + 60]
        name = header[:16].decode("ascii", "replace").rstrip()
        size = int(header[48:58].decode("ascii").strip())
        start = pos + 60
        yield name.rstrip("/"), data[start:start + size]
        pos = start + size + (size & 1)          # members are 2-byte aligned


def load_tar(deb):
    for name, blob in ar_members(deb):
        if name.startswith("data.tar"):
            if name.endswith(".xz"):
                return tarfile.open(fileobj=__import__("io").BytesIO(lzma.decompress(blob)))
            if name.endswith(".gz"):
                return tarfile.open(fileobj=__import__("io").BytesIO(blob), mode="r:gz")
            return tarfile.open(fileobj=__import__("io").BytesIO(blob))
    raise SystemExit("no data.tar in the .deb")


def main():
    if len(sys.argv) < 4:
        raise SystemExit(__doc__)
    deb_path, dest, wanted = sys.argv[1], sys.argv[2], sys.argv[3:]
    with open(deb_path, "rb") as f:
        tar = load_tar(f.read())

    members = {m.name.lstrip("./"): m for m in tar.getmembers()}
    for path in wanted:
        member = members.get(path)
        if member is None:
            raise SystemExit("missing in the .deb: " + path)
        seen = set()
        while member.issym():                    # follow the link to the real file
            if member.name in seen:
                raise SystemExit("symlink loop at " + path)
            seen.add(member.name)
            target = posixpath.normpath(posixpath.join(posixpath.dirname(member.name), member.linkname))
            member = members.get(target)
            if member is None:
                raise SystemExit("dangling symlink at " + path + " -> " + target)
        if not member.isfile():
            raise SystemExit("not a regular file: " + member.name)
        out = os.path.join(dest, path)
        os.makedirs(os.path.dirname(out), exist_ok=True)
        with tar.extractfile(member) as src, open(out, "wb") as dst:
            dst.write(src.read())


if __name__ == "__main__":
    main()
