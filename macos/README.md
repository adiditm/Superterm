# macOS bundle resources

`Superterm.iconset/` holds the icon the `.app` bundle is built with. CI turns
it into `Contents/Resources/Superterm.icns` with `iconutil`, Apple's own tool,
so no pre-built binary has to be committed here — a `.icns` cannot be reviewed
in a diff, an iconset can.

The PNGs are copied byte for byte out of `../app.ico`, which already stores
every size as PNG, so nothing is resampled and the macOS icon matches the
Windows one exactly.

| iconset file | source size in app.ico |
|---|---|
| `icon_16x16.png` | 16x16 |
| `icon_16x16@2x.png` | 32x32 |
| `icon_32x32.png` | 32x32 |
| `icon_32x32@2x.png` | 64x64 |
| `icon_128x128.png` | 128x128 |
| `icon_128x128@2x.png` | 256x256 |
| `icon_256x256.png` | 256x256 |

`app.ico` stops at 256x256, so the 512x512 and 1024x1024 slots are absent and
macOS scales 256x256 up for them. That is visible on a Retina display at large
icon sizes. To fix it properly, regenerate `app.ico` (or add a separate source)
from artwork of at least 1024x1024, then re-extract — upscaling what is here
would only bake in the blur.

`iconutil` accepts a partial iconset, so adding the larger sizes later needs no
change to the workflow.
