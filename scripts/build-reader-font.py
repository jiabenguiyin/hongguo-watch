"""Rebuild the OFL-licensed Watch Kai subset. See third_party/reader-kai.md."""
from hashlib import sha256
from pathlib import Path
import argparse

from fontTools import subset
from fontTools.ttLib import TTFont


SOURCE = "cd74e7f4f293cc70e022227ce4b1143c5dd6c71ad1d42979e95d4e4c3b379cdc"
OUTPUT = Path(__file__).resolve().parents[1] / "app/src/main/assets/reader/kai.ttf"


def repertoire():
    # GB 2312 includes both levels of Chinese characters and punctuation.
    for first in range(0xA1, 0xF8):
        for second in range(0xA1, 0xFF):
            char = bytes((first, second)).decode("gb2312", errors="ignore")
            if char:
                yield ord(char)
    for start, end in [(0x20, 0x180), (0x2000, 0x2070), (0x3000, 0x3040), (0xFF01, 0xFF66)]:
        yield from range(start, end)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path)
    args = parser.parse_args()
    if sha256(args.source.read_bytes()).hexdigest() != SOURCE:
        parser.error("Expected upstream LXGWWenKaiGBLite-Medium.ttf v1.530")
    font = TTFont(args.source, recalcTimestamp=False)
    options = subset.Options()
    options.name_IDs = ["*"]
    options.name_languages = ["*"]
    options.layout_features = ["ccmp", "kern", "liga", "locl"]
    options.hinting = False
    options.notdef_outline = True
    tool = subset.Subsetter(options=options)
    tool.populate(unicodes=set(repertoire()))
    tool.subset(font)
    # Preserve the original copyright and license, rename the modified font.
    names = font["name"]
    names.names = [n for n in names.names if n.nameID not in (1, 2, 3, 4, 5, 6, 16, 17, 18, 21, 22, 25)]
    for locale, family in [(0x409, "Watch Kai"), (0x804, "阅读楷体")]:
        for key, value in {1: family, 2: "Regular", 3: "WatchKai-Regular 1.000",
                           4: family, 5: "Version 1.000", 6: "WatchKai-Regular"}.items():
            names.setName(value, key, 3, 1, locale)
    OUTPUT.parent.mkdir(exist_ok=True, parents=True)
    font.save(OUTPUT)
    print(len(font.getBestCmap()), "characters,", OUTPUT.stat().st_size, "bytes")


if __name__ == "__main__":
    main()
