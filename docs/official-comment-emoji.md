# Official 红果 comment emoji extraction

Episode comment inline emoji (`[笑哭]` …) must match the official 红果 shortcode set and artwork.
**Do not** use Douyin / Veyra / Fluent / other third-party packs as source of truth.

## Official sources

| Piece | Where in official app |
| --- | --- |
| Shortcode map | APK `assets/emoji_config.json` (`version`, `size`, `datas`: id → `[标签]`) |
| Local image fallbacks | `R.drawable` IDs wired in `v27.w0.h0()` from that JSON (53 ids → `res/f/d*.webp`) |
| Online pack (Gecko) | Channel name `emoji`; path `{geckoDir}/emoji/{version}/res/` with `data.json` + `images/emoji_dr_{id}.png` (`KmpCSSEmojiImageDataManager` / `com.dragon.kmp.community.emoji.g0`) |

Verified against official APK **7.4.7.32** (`com.phoenix.read`). Cached split APK under the project store may be reassembled the same way.

## Re-extract

```bash
# 1) Provide the official APK (or cat split parts into one zip-aligned APK)
OFFICIAL_APK=/path/to/hongguo-official.apk

# 2) Run the helper (writes under /tmp/official_emoji and can sync into assets)
python3 scripts/extract-official-comment-emoji.py "$OFFICIAL_APK" \
  --out-assets app/src/main/assets/comment_emoji
```

The script:

1. Reads `assets/emoji_config.json`.
2. Parses the id→`0x7f02….` drawable map from `v27.w0.h0` in the dex (or uses the known 7.4.7.32 table).
3. Resolves each resource id to an APK path via `aapt dump --values resources`.
4. Writes `emoji_dr_{id}.webp`, `map.json` (tag → file), and copies `emoji_config.json` + `NOTICE.txt`.

## Wiring

- UI: `CommentEmoji` loads `assets/comment_emoji/map.json` and draws `ImageSpan`s in `EpisodeCommentAdapter`.
- Shortcodes stay in `EpisodeComments.sanitizeText` / `TimedComments.sanitizeText` (no Unicode expand). If a body already contains Unicode that maps from an official shortcode name via `DanmakuEmoji.glyph`, `CommentEmoji` still swaps in the official webp.
- Danmaku overlay (`DanmakuOverlayView`) reuses the same map via `CommentEmoji.canvasRuns` / `drawCanvas`：贴图边长 = `CommentEmoji.sizePx(textSize)`；缺图剥掉 `[xx]`，无贴图的已知短码回退 Unicode。
