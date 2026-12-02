# מעדכן music — brand assets

The application uses the original raster music-and-download artwork introduced in version 1.0.2: a violet-to-mint note and downward arrow on a dark rounded tile. The exact packaged PNGs were restored from commit `3a8a9ab8c34e0e5dec0cb217545b7e72cf749c26` after the user requested reversal of the vector replacement in version 1.0.4. They have not been regenerated, redrawn, recolored or re-encoded.

The application name remains accessible Hebrew/Latin text. Version 1.0.6 changes only the requested wordmark typography: rounded Varela Round Hebrew in the theme teal, and connected, intrinsically slanted Yellowtail Latin in the theme violet. The original raster artwork remains byte-for-byte unchanged.

## Packaged assets

| File | Use |
| --- | --- |
| `app/src/main/assets/brand-logo.png` | Original 256 × 256 RGBA artwork shared by the page header and settings footer. |
| `app/src/main/res/drawable-nodpi/brand_icon.png` | Original 512 × 512 RGBA Android launcher artwork. |
| `app/src/main/res/drawable/ic_launcher.xml` | Bitmap wrapper for the original launcher artwork. |
| `app/src/main/res/mipmap-anydpi/ic_launcher.xml` | Bitmap fallback entry point for launchers. |
| `app/src/main/res/drawable/launcher_foreground.xml` | Original bitmap foreground with a 12% inset on all sides. |
| `app/src/main/res/drawable/launcher_background.xml` | Original `#050925` adaptive-icon background. |
| `app/src/main/res/mipmap-anydpi-v26/ic_launcher.xml` | Android adaptive icon using the original foreground and background. |
| `app/src/main/res/drawable/ic_notification.xml` | Monochrome notification symbol, separate from the full-color app logo. |

The header and footer load `brand-logo.png` from the packaged local asset origin. `MainActivity` explicitly allows that exact filename and serves it as `image/png`; the existing content security and native asset restrictions remain in force. There is no remote image request.

The vector brand symbol and the Android 13 monochrome launcher override have been removed so they cannot replace or recolor the requested artwork. Future changes to the application should preserve these exact original images unless the user explicitly requests a new logo. The existing UI contract test verifies the image identities and their use by the interface and launcher.

## Original image identities

| Asset | SHA-256 |
| --- | --- |
| `brand-logo.png` | `3befa213c1540f7c046b43c21de5224cb1d0dbe8e6ff3d824951ceaeba5db75a` |
| `brand_icon.png` | `ce84ca33d2463732b48a56e51d494824cafdbfbc8dfa1c8a50b71f7f2e0aa2a7` |

## Design generation record

The new raster artwork was created using the built-in image generation tool. The production prompt was:

> Use case: logo-brand. Asset type: a production-ready square Android launcher icon and in-app brand mark for a sophisticated music-update/download app. Create one exceptionally polished contemporary app icon, no wordmark and no text. The single distinctive emblem must elegantly fuse a musical eighth note with a clearly DOWNWARD arrow into one coherent custom geometric glyph; the arrow must point toward the bottom and music must be unmistakable at a glance. It should feel designed by a top brand studio: refined geometry, graceful continuous shape, meticulously balanced optical weight and negative space, restrained sculpted depth, smooth clean surfaces, crisp edges, premium but not flashy. Use the app's existing visual language of deep midnight/navy, luminous violet and mint/teal. Main glyph may have a tasteful violet-to-teal gradient with controlled highlights, on a dark midnight squircle tile with softly rounded corners. Avoid separate clip-art icons pasted next to each other, avoid an upward arrow, avoid fussy ornaments, rings, sparkles, equalizers, metallic chrome, excessive glass, mockup scenes, shadows outside the tile, lettering and watermarks. Front-facing flat orthographic app asset, centered on a truly transparent background outside the squircle. Icon tile nearly fills the square; internal symbol generous and bold but has safe inset padding so it remains intact under circular Android adaptive masks. One icon only, no alternatives, no presentation board. Think premium music product, immediately legible at 48 pixels.

## Offline wordmark fonts in 1.0.6

Both fonts are packaged under `app/src/main/assets/fonts/`. The trusted WebView origin serves only their two explicitly allowed paths as `font/ttf`; no network font request is required. The existing body font is unchanged.

| Font | Official source | Included license | SHA-256 |
| --- | --- | --- | --- |
| Varela Round | [Google Fonts](https://github.com/google/fonts/tree/main/ofl/varelaround) | `VarelaRound-OFL.txt`, SIL Open Font License 1.1 | `e1e47eb66dbc2ddc106661338e712d9176c9e83c669a82fde155324823d03aa2` |
| Yellowtail | [Google Fonts](https://github.com/google/fonts/tree/main/apache/yellowtail) | `Yellowtail-LICENSE.txt`, Apache License 2.0 | `3e06841b13000975f3cc38aa84e326e601a4378a4c52d50b5e9fee3598c5d236` |

The unmodified TTF files were obtained from the official Google Fonts repository on 2026-11-30. Their character maps contain all letters used by the Hebrew/Latin wordmark. Yellowtail's connected glyph outlines are already slanted; the interface preserves those outlines instead of applying a second synthetic skew.


## In-app Stanga wordmark (1.0.21)

The approved `Music-Updater-Stanga.png` preview (1260 × 288, SHA-256 `5da591976ef0676930ec0dd3c340c4d2adb35d47631ed1a52ce3b2441225b65c`) is the source of `app/src/main/assets/brand-wordmark.webp`. The central artwork was cropped to remove excess side margins and resized to 420 × 141 for the compact header and settings footer. The approved letter shapes, gradient and layout are preserved. The launcher artwork and notification icon are unchanged.

The new image is an explicitly allowlisted WebView asset, served directly from the installed APK as `image/webp`, with no external URL or online font dependency. Both placements retain the original local logo and accessible text as a fallback until the image loads at its expected intrinsic dimensions. An error or unexpected dimensions restores that fallback. The source and packaged asset must match the approved SHA-256 `e1f567c367b8dee5418d7adaff0984d9db3e98be0917b1454c002a86e4cce82a`; the verification script also fully decodes it. UI state and layout tests exercise both placements and the failure fallback.
