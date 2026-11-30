# מעדכן MUSIC — brand assets

Version 1.0.2 replaces the earlier separate note/arrow artwork with a single music-and-download mark. The dark tile, violet-to-mint gradient, generous note shapes and downward arrow are designed to remain readable at launcher size. There is no text inside the icon; the application name remains real, accessible text in Android and in the interface.

## Production assets

| File | Use |
| --- | --- |
| [`brand_icon.png`](../app/src/main/res/drawable-nodpi/brand_icon.png) | 512 × 512 RGBA Android launcher artwork. |
| [`brand-logo.png`](../app/src/main/assets/brand-logo.png) | 256 × 256 RGBA interface artwork, served locally by the app. |
| [`ic_launcher.xml`](../app/src/main/res/mipmap-anydpi-v26/ic_launcher.xml) | Android adaptive icon with an inset foreground and matching dark background. |
| [`ic_notification.xml`](../app/src/main/res/drawable/ic_notification.xml) | A monochrome music/download symbol for notifications. |

The adaptive inset keeps the musical notes and arrow within the launcher mask. The interface uses the same raster design in both light and dark appearance. The PNG assets were resized for packaging without changing the artwork.

## Design generation record

The new raster artwork was created using the built-in image generation tool. The production prompt was:

> Use case: logo-brand. Asset type: a production-ready square Android launcher icon and in-app brand mark for a sophisticated music-update/download app. Create one exceptionally polished contemporary app icon, no wordmark and no text. The single distinctive emblem must elegantly fuse a musical eighth note with a clearly DOWNWARD arrow into one coherent custom geometric glyph; the arrow must point toward the bottom and music must be unmistakable at a glance. It should feel designed by a top brand studio: refined geometry, graceful continuous shape, meticulously balanced optical weight and negative space, restrained sculpted depth, smooth clean surfaces, crisp edges, premium but not flashy. Use the app's existing visual language of deep midnight/navy, luminous violet and mint/teal. Main glyph may have a tasteful violet-to-teal gradient with controlled highlights, on a dark midnight squircle tile with softly rounded corners. Avoid separate clip-art icons pasted next to each other, avoid an upward arrow, avoid fussy ornaments, rings, sparkles, equalizers, metallic chrome, excessive glass, mockup scenes, shadows outside the tile, lettering and watermarks. Front-facing flat orthographic app asset, centered on a truly transparent background outside the squircle. Icon tile nearly fills the square; internal symbol generous and bold but has safe inset padding so it remains intact under circular Android adaptive masks. One icon only, no alternatives, no presentation board. Think premium music product, immediately legible at 48 pixels.
