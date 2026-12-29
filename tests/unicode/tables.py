#!/usr/bin/env python3
"""Writes nv_unicode_tables.h, the tables of std.unicode, from the files of the Unicode Character Database.

    tables.py <directory with the UCD files> <nv_unicode_tables.h>

run.sh downloads the files and calls this. The tables are: one record of properties for each code point,
found through a table of blocks of 256; what each code point decomposes to, one step; the pairs that
compose; and what each folds to for a comparison without case.
"""
import sys, os

CATEGORIES = ["Cn", "Lu", "Ll", "Lt", "Lm", "Lo", "Mn", "Mc", "Me", "Nd", "Nl", "No", "Pc", "Pd", "Ps", "Pe", "Pi", "Pf", "Po",
              "Sm", "Sc", "Sk", "So", "Zs", "Zl", "Zp", "Cc", "Cf", "Cs", "Co"]
BREAKS = ["Other", "CR", "LF", "Control", "Extend", "ZWJ", "Regional_Indicator", "Prepend", "SpacingMark", "L", "V", "T", "LV", "LVT"]
PICTURE, CONSONANT, EXTENDS, LINKER = 1, 2, 4, 8


def lines(path):
    with open(path, encoding="utf-8") as f:
        for line in f:
            line = line.split("#")[0].strip()
            if line:
                yield [part.strip() for part in line.split(";")]


def span(text):
    ends = text.split("..")
    return range(int(ends[0], 16), int(ends[-1], 16) + 1)


def main(ucd, out):
    version = open(os.path.join(ucd, "CaseFolding.txt"), encoding="utf-8").readline().split("-")[1].split(".txt")[0]
    category = [0] * 0x110000
    combining = [0] * 0x110000
    breaking = [0] * 0x110000
    flags = [0] * 0x110000
    decomposed = {}
    first = None
    for row in lines(os.path.join(ucd, "UnicodeData.txt")):
        cp = int(row[0], 16)
        if row[1].endswith(", First>"):
            first = cp
            continue
        for c in range(first if row[1].endswith(", Last>") else cp, cp + 1):
            category[c] = CATEGORIES.index(row[2])
            combining[c] = int(row[3])
        first = None
        if row[5]:
            parts = row[5].split()
            compat = parts[0].startswith("<")
            decomposed[cp] = (compat, [int(p, 16) for p in parts[1 if compat else 0:]])
    for row in lines(os.path.join(ucd, "GraphemeBreakProperty.txt")):
        for c in span(row[0]):
            breaking[c] = BREAKS.index(row[1])
    for row in lines(os.path.join(ucd, "emoji-data.txt")):
        if row[1] == "Extended_Pictographic":
            for c in span(row[0]):
                flags[c] |= PICTURE
    for row in lines(os.path.join(ucd, "DerivedCoreProperties.txt")):
        if row[1] == "InCB":
            for c in span(row[0]):
                flags[c] |= {"Consonant": CONSONANT, "Extend": EXTENDS, "Linker": LINKER}[row[2]]
    excluded = {int(row[0], 16) for row in lines(os.path.join(ucd, "CompositionExclusions.txt"))}
    folds = {int(row[0], 16): [int(p, 16) for p in row[2].split()] for row in lines(os.path.join(ucd, "CaseFolding.txt")) if row[1] in "CF"}

    records, numbers, blocks, block_numbers, stage = [], {}, [], {}, []
    for high in range(0x1100):
        block = []
        for c in range(high << 8, (high << 8) + 256):
            record = (category[c], combining[c], breaking[c], flags[c])
            if record not in numbers:
                numbers[record] = len(records)
                records.append(record)
            block.append(numbers[record])
        block = tuple(block)
        if block not in block_numbers:
            block_numbers[block] = len(blocks)
            blocks.append(block)
        stage.append(block_numbers[block])

    pool, steps = [], []
    for cp in sorted(decomposed):
        compat, to = decomposed[cp]
        steps.append((cp, len(pool), len(to), 1 if compat else 0))
        pool += to
    pairs = sorted((to[0], to[1], cp) for cp, (compat, to) in decomposed.items()
                   if not compat and len(to) == 2 and cp not in excluded and combining[cp] == 0 and combining[to[0]] == 0)
    fold_pool, fold_steps = [], []
    for cp in sorted(folds):
        fold_steps.append((cp, len(fold_pool), len(folds[cp])))
        fold_pool += folds[cp]
    assert len(pool) < 65536 and len(fold_pool) < 65536 and len(records) < 256 and len(blocks) < 65536

    def rows(values, per=16, form="%d"):
        return "\n".join("    " + ", ".join(form % v for v in values[i:i + per]) + "," for i in range(0, len(values), per))

    with open(out, "w", encoding="utf-8") as f:
        f.write("/* The tables of std.unicode, written by tests/unicode/tables.py from the Unicode Character Database. Do not edit. */\n")
        f.write('#define NV_UNICODE_VERSION "%s"\n\n' % version)
        f.write("/* The general categories, by the number a record gives; two letters each. */\n")
        f.write('static const char nv_uni_categories[] = "%s";\n\n' % "".join(CATEGORIES))
        f.write("/* What is known of a code point: its category, its combining class, how it breaks, and NV_UNI_… flags. */\n")
        f.write("typedef struct { uint8_t category, combining, breaking, flags; } NvUniRecord;\n")
        f.write("static const NvUniRecord nv_uni_records[%d] = {\n%s\n};\n\n" % (len(records), "\n".join("    {%d, %d, %d, %d}," % r for r in records)))
        f.write("/* The block of each 256 code points, and in each block the record of each. */\n")
        f.write("static const uint16_t nv_uni_stage[%d] = {\n%s\n};\n" % (len(stage), rows(stage)))
        f.write("static const uint8_t nv_uni_blocks[%d][256] = {\n%s\n};\n\n" % (len(blocks), "\n".join("  {\n%s\n  }," % rows(list(b)) for b in blocks)))
        f.write("/* One step of decomposition: `count` code points of the pool from `at`; `compat` for one that is not canonical. Sorted. */\n")
        f.write("typedef struct { uint32_t from; uint16_t at; uint8_t count, compat; } NvUniStep;\n")
        f.write("static const NvUniStep nv_uni_steps[%d] = {\n%s\n};\n" % (len(steps), "\n".join("    {0x%X, %d, %d, %d}," % s for s in steps)))
        f.write("static const uint32_t nv_uni_pool[%d] = {\n%s\n};\n\n" % (len(pool), rows(pool, 12, "0x%X")))
        f.write("/* The pairs that compose, sorted by both. */\n")
        f.write("typedef struct { uint32_t first, second, both; } NvUniPair;\n")
        f.write("static const NvUniPair nv_uni_pairs[%d] = {\n%s\n};\n\n" % (len(pairs), "\n".join("    {0x%X, 0x%X, 0x%X}," % p for p in pairs)))
        f.write("/* What a code point folds to where case is not to count (the common and the full foldings). Sorted. */\n")
        f.write("typedef struct { uint32_t from; uint16_t at; uint8_t count; } NvUniFold;\n")
        f.write("static const NvUniFold nv_uni_folds[%d] = {\n%s\n};\n" % (len(fold_steps), "\n".join("    {0x%X, %d, %d}," % s for s in fold_steps)))
        f.write("static const uint32_t nv_uni_fold_pool[%d] = {\n%s\n};\n" % (len(fold_pool), rows(fold_pool, 12, "0x%X")))
    print("Unicode %s: %d records, %d blocks, %d decompositions, %d pairs, %d foldings" % (version, len(records), len(blocks), len(steps), len(pairs), len(fold_steps)))


if __name__ == "__main__":
    main(sys.argv[1], sys.argv[2])
