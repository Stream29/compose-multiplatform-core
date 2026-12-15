# Compose UI & UI Text Wasm maintenance

- This standalone multi-leaf producer lives on the `kodex-ui-wasm` branch of
  [Stream29/compose-multiplatform-core](https://github.com/Stream29/compose-multiplatform-core).
  Product builds consume its immutable Maven binaries, never this source build.
- It rebuilds explicit Wasm leaves from official `1.11.1` upstream source archives
  (upstream tag `v1.11.1`, commit `73ac84978a9e4ddca7e062dc0ee357ad875450fa`,
  tree `7985e1225865abd7591c8de83ba4a2dc7c5d39b8`). Upstream source archive,
  original source file, patch, and patched source hashes are strictly checked:
  - Root project `:` (`org.jetbrains.compose.ui:ui-wasm-js`): narrow patches
    `semantics.patch` (repairing browser semantics owner reattachment, disabled
    state, explicit control roles, and checked/selected state against
    `ComposeWebSemanticsListener.kt`), `webgl-recovery.patch` (adding the
    fourth-plane WebGL surface recovery state machine, dynamic `() -> Density`,
    single-flight independent-task resize swap, FIFO barrier rAF on
    `ContextLost -> Restoring`, foreground `document` `visibilitychange`/
    `pageshow` redraw confirmation, revocable `ResizeObserver`/media listeners,
    and structured `compose-web-renderer-failed` CustomEvent across
    `ComposeWindowInternal.web.kt` and `WebDragAndDropManager.kt`), then
    `web-focus-hygiene.patch`. The latter releases the temporary clipboard
    textarea after dispatch or a 150 ms fallback in `ComposeWindowInternal.web.kt`.
    `BackingDomInput.kt` cancels stale focus retries on blur or disposal while
    retaining the iOS focus retry. Neither path takes focus from another editor;
    focus returns only to the owning canvas in a visible, focused document.
    Publishes
    the exact 5-file closure (`.pom`, `.module`, `.klib`, `-sources.jar`,
    `-kotlin_resources.kotlin_resources.zip`, with
    `unique_name=org.jetbrains.compose.ui\:ui` and `-Xklib-relative-path-base`
    for cross-checkout reproducible KLIBs) and bundles `LICENSE.txt` plus this
    file as `KODEX-NOTICE.md` under `META-INF/androidx/compose/ui/ui/`.
  - Subproject `:ui-text` (`org.jetbrains.compose.ui:ui-text-wasm-js`): narrow
    patch `ui-text/prepared-typeface.patch` against
    `skikoMain/androidx/compose/ui/text/platform/PlatformFont.skiko.kt` adding
    `PreparedTypeface` and validating non-empty faces and non-blank aliases
    before registering into `FontCache` (published and pinned at
    `1.11.1-kodex.6e550fd2196e`; never republished under new commits when
    staging `ui`). Publishes the exact 4-file closure
    (`.pom`, `.module`, `.klib`, `-sources.jar`, with `unique_name=org.jetbrains.compose.ui\:ui-text`)
    and bundles `LICENSE.txt` plus `ui-text/NOTICE.md` as `KODEX-NOTICE.md` under
    `META-INF/androidx/compose/ui/ui-text/`.
- Toolchain: Java 25, Gradle 9.6.1, Kotlin/Compose compiler 2.4.20,
  Compose plugin 1.11.1, source language 2.3 and Skiko 0.144.6.
- Versions are `1.11.1-kodex.<12-character producer commit>`. No official version
  is overwritten. Official roots (`ui:1.11.1`, `ui-text:1.11.1`), other Compose
  modules, and Native/JVM variants stay official.

## Build and verify

- Pass the exact clean source commit's version through `-PforkVersion`.
- Stage **only one explicit leaf** using a project-qualified Gradle task:
  - For `ui`: `./gradlew :publishWasmJsPublicationToForkStagingRepository -PforkVersion=<ver>`
  - For `ui-text`: `./gradlew :ui-text:publishWasmJsPublicationToForkStagingRepository -PforkVersion=<ver>`
  - Gradle writes only to the task-local `build/fork-staging` repository; remote,
    Maven Local, and unqualified multi-leaf staging are blocked.
- Normalize and validate the exact leaf with:
  `python3 publication.py prepare --leaf <ui|ui-text> --version <ver>`.
  The self-contained metadata must not redirect to an unpublished fork root and
  prints the canonical sorted SHA-256 digests (`payloadSha256` and `files`).
- For `ui`, run `./gradlew -p binary-probe -PuiForkVersion=<ver> wasmJsBrowserTest`
  against `build/verified-maven` and the pinned UI Text leaf. Require all 21
  probes: 4 accessibility, 5 PreparedTypeface, 7 WebGL and 5 DOM focus cases.
- For `ui-text`, run the separate `binary-probe` build against `build/verified-maven` plus the
  pinned `ui-wasm-js:1.11.1-kodex.f055e1ea6835` from GitHub Packages:
  `./gradlew -p binary-probe -PuiForkVersion=1.11.1-kodex.f055e1ea6835 -PforkTextVersion=<ver> wasmJsBrowserTest`.
  It resolves official `ui:1.11.1` and `ui-text:1.11.1` roots plus both fork
  leaves, dynamically passes the resolved `ui-wasm-js` klib to `-Xfriend-modules`,
  and executes all four strict accessibility regressions plus all
  `PreparedTypefaceTest` browser probes.
- Verify the product's optimized Wasm and browser acceptance, obtain independent
  release authorization, and pin the verified leaf's sorted SHA-256 digests in
  Kodex's `dependency-fix/scripts/compose.py` BEFORE pushing any gitlink that
  triggers CI publication. `compose.py seal` aborts if rebuilt bytes diverge.
