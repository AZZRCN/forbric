#!/usr/bin/env python3
"""Independent read-only NBT dumper used by the toolkit persistence proofs.

This tool deliberately shares NO code with the toolkit mod and loads no game
class: it parses the bytes the game wrote (level.dat, players/*.dat,
data/minecraft/*.dat and region/*.mca) so a persistence claim can be checked
without the mod installed. It never writes anything.

Usage:
  python nbt_dump.py --file <path> [--file <path> ...] [--find KEY ...]
                     [--max-depth N] [--limit N]

  --find KEY    print every value whose tree path ends in KEY (repeatable)
  --grep TEXT   print every leaf whose rendered value contains TEXT (repeatable)
  --all         print every leaf (bounded by --limit)
  region files are expanded chunk by chunk.

Output lines:
  [file] <nbt-path> = <value>            (leaves)
  [file] <nbt-path> : <container summary>
"""
import argparse
import gzip
import io
import struct
import sys
import zlib

TAG_NAMES = {
    0: "End", 1: "Byte", 2: "Short", 3: "Int", 4: "Long", 5: "Float",
    6: "Double", 7: "ByteArray", 8: "String", 9: "List", 10: "Compound",
    11: "IntArray", 12: "LongArray",
}


class Reader:
    def __init__(self, data):
        self.data = data
        self.pos = 0

    def take(self, n):
        if self.pos + n > len(self.data):
            raise EOFError("truncated NBT at %d (need %d)" % (self.pos, n))
        out = self.data[self.pos:self.pos + n]
        self.pos += n
        return out

    def u1(self):
        return self.take(1)[0]

    def i1(self):
        return struct.unpack(">b", self.take(1))[0]

    def i2(self):
        return struct.unpack(">h", self.take(2))[0]

    def u2(self):
        return struct.unpack(">H", self.take(2))[0]

    def i4(self):
        return struct.unpack(">i", self.take(4))[0]

    def i8(self):
        return struct.unpack(">q", self.take(8))[0]

    def f4(self):
        return struct.unpack(">f", self.take(4))[0]

    def f8(self):
        return struct.unpack(">d", self.take(8))[0]

    def string(self):
        n = self.u2()
        return self.take(n).decode("utf-8", "replace")


def read_payload(r, tag):
    if tag == 1:
        return r.i1()
    if tag == 2:
        return r.i2()
    if tag == 3:
        return r.i4()
    if tag == 4:
        return r.i8()
    if tag == 5:
        return r.f4()
    if tag == 6:
        return r.f8()
    if tag == 7:
        n = r.i4()
        return list(r.take(n))
    if tag == 8:
        return r.string()
    if tag == 9:
        item = r.u1()
        n = r.i4()
        return [read_payload(r, item) for _ in range(n)]
    if tag == 10:
        out = {}
        while True:
            t = r.u1()
            if t == 0:
                return out
            name = r.string()
            out[name] = (t, read_payload(r, t))
    if tag == 11:
        n = r.i4()
        return [r.i4() for _ in range(n)]
    if tag == 12:
        n = r.i4()
        return [r.i8() for _ in range(n)]
    raise ValueError("unknown NBT tag %d" % tag)


def parse_nbt(data, offset=0):
    r = Reader(data)
    r.pos = offset
    tag = r.u1()
    if tag != 10:
        raise ValueError("root tag is %s, expected Compound" % TAG_NAMES.get(tag, tag))
    name = r.string()
    return name, read_payload(r, 10)


def decode_region(path):
    """Yield (chunk-x, chunk-z, name, compound) for every chunk in a region file."""
    with open(path, "rb") as handle:
        raw = handle.read()
    if len(raw) < 8192:
        return
    # Region files are named r.<x>.<z>.mca.
    parts = path.replace("\\", "/").rsplit("/", 1)[-1].split(".")
    base_x = int(parts[-3])
    base_z = int(parts[-2])
    for index in range(1024):
        entry = raw[index * 4:index * 4 + 4]
        offset_sectors = (entry[0] << 16) | (entry[1] << 8) | entry[2]
        sectors = entry[3]
        if offset_sectors == 0 or sectors == 0:
            continue
        start = offset_sectors * 4096
        if start + 5 > len(raw):
            continue
        length = struct.unpack(">I", raw[start:start + 4])[0]
        compression = raw[start + 4]
        payload = raw[start + 5:start + 4 + length]
        if compression == 1:
            payload = gzip.decompress(payload)
        elif compression == 2:
            payload = zlib.decompress(payload)
        elif compression == 3:
            pass
        elif compression == 128:
            # External chunk: length(4) + compression byte is followed by the
            # .mcc file name; the payload lives in a sibling file.
            name = payload.rstrip(b"\x00").decode("ascii", "replace")
            with open(path.rsplit("/", 1)[0] + "/" + name, "rb") as handle:
                payload = gzip.decompress(handle.read())
        else:
            continue
        try:
            _root, root = parse_nbt(payload)
        except Exception as failure:  # noqa: BLE001 - report, never guess
            print("[%s] chunk (%d,%d) PARSE-FAIL %s" % (path, base_x * 32 + index % 32,
                                                       base_z * 32 + index // 32, failure))
            continue
        yield (base_x * 32 + index % 32, base_z * 32 + index // 32, _root, root)


def display(value, tag):
    if isinstance(value, float):
        return repr(value)
    if isinstance(value, (bytes, bytearray)):
        return "<%d bytes>" % len(value)
    if isinstance(value, (list, dict)):
        if isinstance(value, list) and value and not isinstance(value[0], (dict, list)):
            shown = ", ".join(repr(item) for item in value[:12])
            return "[%s%s]" % (shown, "" if len(value) <= 12 else ", ...")
        return "<%s len=%d>" % (TAG_NAMES.get(tag, tag), len(value))
    return repr(value)


def walk(path, tag, node, find, grep, want_all, out, limit, max_depth):
    if len(out) >= limit:
        return
    if tag == 10:
        if not node:
            return
        if not isinstance(node, dict):
            # Region payloads can nest a list directly under a list (for example
            # block_entities -> Items -> item compound). The caller passes no tag
            # for those, so infer it here instead of calling .items() on a list.
            infer = 9 if isinstance(node, list) else 0
            if infer:
                walk(path, infer, node, find, grep, want_all, out, limit, max_depth)
            elif want_all or any(path.endswith(k) for k in find) or any(
                    g in display(node, tag) for g in grep):
                out.append("%s = %s" % (path, display(node, tag)))
            return
        if max_depth and path.count(".") >= max_depth:
            return
        for key, (child_tag, child) in node.items():
            child_path = key if not path else path + "." + key
            walk(child_path, child_tag, child, find, grep, want_all, out, limit, max_depth)
        return
    if tag == 9:
        if not node:
            return
        leafish = not isinstance(node[0], (dict, list))
        if leafish:
            if want_all or any(path.endswith(k) for k in find) or any(
                    g in display(node, tag) for g in grep):
                out.append("%s = %s" % (path, display(node, tag)))
            return
        for index, child in enumerate(node):
            child_tag = 10 if isinstance(child, dict) else (9 if isinstance(child, list) else 0)
            walk("%s[%d]" % (path, index), child_tag, child, find, grep, want_all, out, limit,
                 max_depth)
        return
    if want_all or any(path.endswith(k) for k in find) or any(g in display(node, tag) for g in grep):
        out.append("%s = %s" % (path, display(node, tag)))


def dump_one(path, find, grep, want_all, limit, max_depth, entity_tag=""):
    try:
        with open(path, "rb") as handle:
            raw = handle.read()
    except OSError as failure:
        print("[%s] READ-FAIL %s" % (path, failure))
        return 2

    documents = []
    if path.lower().endswith(".mca"):
        for cx, cz, name, root in decode_region(path):
            prefix = "chunk(%d,%d)%s" % (cx, cz, ("/" + name) if name else "")
            if entity_tag:
                entities_tag = root.get("Entities")
                if not entities_tag:
                    continue
                for index, entity in enumerate(entities_tag[1]):
                    tags = entity.get("Tags")
                    if not tags:
                        continue
                    names = [str(item) for item in tags[1]]
                    if entity_tag in names:
                        documents.append((prefix + ".Entities[%d]" % index, entity))
                continue
            documents.append((prefix, root))
    else:
        try:
            if raw[:2] == b"\x1f\x8b":
                raw = gzip.decompress(raw)
            _name, root = parse_nbt(raw)
        except Exception as failure:  # noqa: BLE001
            print("[%s] PARSE-FAIL %s" % (path, failure))
            return 2
        documents.append(("", root))

    for prefix, root in documents:
        out = []
        # ``root`` for an entity is the Compound payload itself (no (tag, value)
        # wrapper); wrap it so walk() sees the same shape in both modes.
        walk(prefix, 10, root, find, grep, want_all, out, limit, max_depth)
        for line in out:
            print("[%s] %s" % (path, line))
    return 0


def main(argv):
    parser = argparse.ArgumentParser()
    parser.add_argument("--file", action="append", default=[], required=True)
    parser.add_argument("--find", action="append", default=[])
    parser.add_argument("--grep", action="append", default=[])
    parser.add_argument("--all", action="store_true")
    parser.add_argument("--limit", type=int, default=4000)
    parser.add_argument("--max-depth", type=int, default=0)
    parser.add_argument("--entity-tag", default="",
                        help="region only: dump the whole compound of entities carrying this scoreboard tag")
    args = parser.parse_args(argv)
    code = 0
    for path in args.file:
        code = max(code, dump_one(path, args.find, args.grep, args.all, args.limit,
                                  args.max_depth, args.entity_tag))
    return code


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
