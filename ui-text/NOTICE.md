# Compose UI Text Wasm — Kodex Modification Notice

- Upstream artifact: `org.jetbrains.compose.ui:ui-text-wasm-js:1.11.1`
  (`JetBrains/compose-multiplatform-core` tag `v1.11.1`,
  commit `73ac84978a9e4ddca7e062dc0ee357ad875450fa`,
  tree `7985e1225865abd7591c8de83ba4a2dc7c5d39b8`,
  upstream sources JAR SHA-256
  `14fa98e386cea2e16d819c255fe27f39f68d2f60be5520a6c73353be3f9d02e3`).
- Fork producer branch:
  [Stream29/compose-multiplatform-core (`kodex-ui-wasm`)](https://github.com/Stream29/compose-multiplatform-core/tree/kodex-ui-wasm).
- Modified file:
  `skikoMain/androidx/compose/ui/text/platform/PlatformFont.skiko.kt`
  (original SHA-256 `22e5efacf689e4c8c8cf827aaf9a5b6acce62a31042d1d79e8214a49f69099ee`,
  patched via `ui-text/prepared-typeface.patch`, patch SHA-256
  `14c193557f17e5c03d6b2ddac762043ed4d4665faeb3bf3f16121d750870a58c`,
  patched SHA-256 `e6c19a74481fdbb036193703fcee0b2b6c8034a195d57a37cf4153f760e6122e`).
- Summary of changes:
  1. Adds the public `androidx.compose.ui.text.platform.PreparedTypeface` interface
     extending `androidx.compose.ui.text.font.Typeface` with
     `faces(weight: FontWeight, style: FontStyle): List<Pair<String, org.jetbrains.skia.Typeface>>`.
  2. Adds an entry branch in `FontCache.loadPlatformTypes` for `LoadedFontFamily`
     backed by `PreparedTypeface` that validates non-empty faces and all non-blank
     aliases before registering each `(alias, face)` via `ensureRegistered` and
     returning `FontLoadResult(faces.first().second, faces.map { it.first })`.
- License: The upstream Apache License, Version 2.0 (`LICENSE.txt`) is retained
  unmodified alongside this modification notice.
