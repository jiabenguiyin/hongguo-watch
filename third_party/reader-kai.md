# Watch Kai / 阅读楷体

The bundled reading preset in [kai.ttf](../app/src/main/assets/reader/kai.ttf) is a renamed, modified subset of [LXGW WenKai GB Lite v1.530](https://github.com/lxgw/LxgwWenkaiGB-Lite/tree/v1.530). The original font is based on [Klee](https://github.com/fontworks-fonts/Klee). The font remains under the SIL Open Font License 1.1. The [original copyright notice and complete license](../app/src/main/assets/reader/OFL.txt) are included in the APK beside the font.

The subset includes GB 2312 characters and selected Latin and punctuation ranges. The family and PostScript names were changed, the font was subsetted and hinting was removed. The app displays this preset as 「楷体」.

To reproduce it, download [the original Medium TTF](https://github.com/lxgw/LxgwWenkaiGB-Lite/blob/v1.530/fonts/TTF/LXGWWenKaiGBLite-Medium.ttf) and install fonttools 4.40.0 in a Python 3 environment. Run the following command from the project root.

```sh
python scripts/build-reader-font.py /path/to/LXGWWenKaiGBLite-Medium.ttf
```

The script checks the original SHA-256 before building. The Android build uses the checked-in font and requires no font download or Python environment.
