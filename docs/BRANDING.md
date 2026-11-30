# מעדכן music — brand assets

Version 1.0.4 uses a repository-native vector mark: two music notes and a clearly downward download arrow, with a violet/mint palette on a dark rounded tile. The wordmark is real accessible Hebrew/Latin text. The compact Hebrew line and larger lowercase music line keep the requested name while allowing a deliberate visual hierarchy.

## Packaged assets

| File | Use |
| --- | --- |
| `app/src/main/assets/index.html` | Inline SVG in the page header and footer; no image request or remote origin. |
| `app/src/main/res/drawable/launcher_foreground.xml` | Vector foreground for Android adaptive masks. |
| `app/src/main/res/drawable/launcher_background.xml` | Local vector background. |
| `app/src/main/res/drawable/ic_launcher.xml` | Vector fallback launcher. |
| `app/src/main/res/mipmap-anydpi/ic_launcher.xml` | Fallback entry point. |
| `app/src/main/res/mipmap-anydpi-v26/ic_launcher.xml` | Android adaptive icon. |
| `app/src/main/res/mipmap-anydpi-v33/ic_launcher.xml` | Adaptive icon with a monochrome layer for themed launchers. |
| `app/src/main/res/drawable/ic_notification.xml` | Monochrome notification music/download mark. |

The old `brand-logo.png` and `brand_icon.png` are removed. The versions inspected in the repository were valid PNG artwork; the user's displayed NetFree block page was not reproduced from those bytes. Replacing both image paths removes that cached/raster dependency: the visible in-app logo is part of the HTML, and launcher artwork is compiled from local vectors. There is no external image fetch to be filtered and no weakened network policy.

The earlier 1.0.2 raster was generated artwork. The new vector adapts the established music/downward-arrow concept rather than introducing downloaded artwork. Layout and screenshot verification are recorded in [VERIFICATION.md](VERIFICATION.md).
