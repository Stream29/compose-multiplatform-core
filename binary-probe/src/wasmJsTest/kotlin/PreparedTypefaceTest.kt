@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package androidx.compose.ui.text.platform.probe

import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.text.Paragraph
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontSynthesis
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.createFontFamilyResolver
import androidx.compose.ui.text.platform.Font
import androidx.compose.ui.text.platform.FontLoadResult
import androidx.compose.ui.text.platform.PreparedTypeface
import androidx.compose.ui.text.platform.Typeface
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Data
import org.jetbrains.skia.FontMgr
import org.jetbrains.skia.FontMgrWithFallback
import org.jetbrains.skia.Point
import org.jetbrains.skia.paragraph.TypefaceFontProviderWithFallback
import org.jetbrains.skia.shaper.RunHandler
import org.jetbrains.skia.shaper.RunInfo
import org.jetbrains.skia.shaper.Shaper
import org.jetbrains.skia.shaper.ShapingOptions
import org.jetbrains.skiko.wasm.onWasmReady
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.jetbrains.skia.Font as SkFont
import org.jetbrains.skia.Typeface as SkTypeface

class PreparedTypefaceTest {
    @Test
    fun preparedTypefaceResolvesMultipleWeightsAndStylesWithoutRegressingDefaultFamilies() = runTest {
        withContext(Dispatchers.Default) {
            ready()
            val fixture = ProbeFontFixture(ownerId = 1)
            try {
                val resolver = createFontFamilyResolver()
                val weights = listOf(
                    FontWeight.Normal,
                    FontWeight.Medium,
                    FontWeight.SemiBold,
                    FontWeight.Bold,
                )
                for (weight in weights) {
                    for (style in listOf(FontStyle.Normal, FontStyle.Italic)) {
                        val expectedSans = fixture.preparedSans.faces(weight, style)
                        val sansResult = resolver.resolve(
                            fontFamily = fixture.sansFamily,
                            fontWeight = weight,
                            fontStyle = style,
                            fontSynthesis = FontSynthesis.All,
                        ).value as FontLoadResult
                        assertEquals(expectedSans.first().second.uniqueId, sansResult.typeface?.uniqueId)
                        assertEquals(expectedSans.map { it.first }, sansResult.aliases)

                        val expectedMono = fixture.preparedMono.faces(weight, style)
                        val monoResult = resolver.resolve(
                            fontFamily = fixture.monoFamily,
                            fontWeight = weight,
                            fontStyle = style,
                            fontSynthesis = FontSynthesis.All,
                        ).value as FontLoadResult
                        assertEquals(expectedMono.first().second.uniqueId, monoResult.typeface?.uniqueId)
                        assertEquals(expectedMono.map { it.first }, monoResult.aliases)
                    }
                }

                // Default, generic, FontListFontFamily, and single SkiaBackedTypeface paths remain intact.
                val defaultResult = resolver.resolve(FontFamily.Default).value as FontLoadResult
                val genericSansResult = resolver.resolve(FontFamily.SansSerif).value as FontLoadResult
                val genericMonoResult = resolver.resolve(FontFamily.Monospace).value as FontLoadResult
                val genericSerifResult = resolver.resolve(FontFamily.Serif).value as FontLoadResult
                assertTrue(defaultResult.aliases.isNotEmpty())
                assertEquals(genericSansResult.aliases, defaultResult.aliases)
                assertTrue(genericMonoResult.aliases.isNotEmpty())
                assertTrue(genericSerifResult.aliases.isNotEmpty())
                assertNotEquals(genericSansResult.aliases, genericMonoResult.aliases)

                val loadedFontFamily = FontFamily(
                    Font("probe-loaded-font", fixture.mono400Bytes, FontWeight.Normal),
                )
                val loadedResult = resolver.resolve(loadedFontFamily, FontWeight.Normal).value as FontLoadResult
                assertNotNull(loadedResult.typeface)
                assertTrue(loadedResult.aliases.isNotEmpty())

                val singleBackedFamily = FontFamily(Typeface(fixture.mono400, "probe-single-skia-backed"))
                val singleBackedResult = resolver.resolve(singleBackedFamily).value as FontLoadResult
                assertEquals(fixture.mono400.uniqueId, singleBackedResult.typeface?.uniqueId)
                assertEquals(listOf("probe-single-skia-backed"), singleBackedResult.aliases)
            } finally {
                fixture.close()
            }
        }
    }

    @Test
    fun preparedTypefaceMixedScriptShapesDistinctRunsGlyphsWidthsAndPixels() = runTest {
        withContext(Dispatchers.Default) {
            ready()
            val fixture = ProbeFontFixture(ownerId = 2)
            try {
                // Verify glyph coverage directly on the parsed Skia typefaces.
                val monoGlyphA = fixture.mono400.getUTF32Glyph('A'.code)
                val monoGlyphCjk = fixture.mono400.getUTF32Glyph('中'.code)
                val cjkGlyphA = fixture.cjk400.getUTF32Glyph('A'.code)
                val cjkGlyphCjk = fixture.cjk400.getUTF32Glyph('中'.code)
                assertTrue(monoGlyphA > 0, "Mono typeface must contain ASCII 'A'.")
                assertEquals(0.toShort(), monoGlyphCjk, "Mono typeface must lack CJK '中' to force fallback.")
                assertTrue(cjkGlyphA > 0 && cjkGlyphCjk > 0, "CJK typeface must contain both 'A' and '中'.")

                val resolver = createFontFamilyResolver()
                val resolvedMonoNormal = resolver.resolve(
                    fixture.monoFamily,
                    FontWeight.Normal,
                    FontStyle.Normal,
                    FontSynthesis.All,
                ).value as FontLoadResult
                assertEquals(
                    listOf(fixture.monoAlias(400), fixture.cjkAlias(400)),
                    resolvedMonoNormal.aliases,
                )

                // Shape mixed script "A中" via Skia Shaper + RunHandler to prove distinct per-run faces and glyphs.
                val runs = shapeRuns(
                    text = "A中",
                    primaryFace = requireNotNull(resolvedMonoNormal.typeface),
                    faces = fixture.preparedMono.faces(FontWeight.Normal, FontStyle.Normal),
                    fontSize = 20f,
                )
                assertEquals(2, runs.size, "Mixed script 'A中' must split into two distinct shaping runs: $runs")
                assertEquals(0, runs[0].rangeBegin)
                assertEquals(1, runs[0].rangeSize)
                assertEquals(fixture.mono400.uniqueId, runs[0].typefaceUniqueId)
                assertEquals(listOf(monoGlyphA), runs[0].glyphs)
                assertEquals(1, runs[1].rangeBegin)
                assertEquals(3, runs[1].rangeSize)
                assertEquals(fixture.cjk400.uniqueId, runs[1].typefaceUniqueId)
                assertEquals(listOf(cjkGlyphCjk), runs[1].glyphs)

                // Verify full Compose Paragraph layout widths and rasterized pixels through FontCache.
                val monoNormalParagraph = layoutParagraph("A中", fixture.monoFamily, FontWeight.Normal, resolver)
                val sansNormalParagraph = layoutParagraph("A中", fixture.sansFamily, FontWeight.Normal, resolver)
                val monoBoldParagraph = layoutParagraph("A中", fixture.monoFamily, FontWeight.Bold, resolver)

                // Mono Normal: 'A' = 500/1000 * 20 = 10px, '中' = 1000/1000 * 20 = 20px, total = 30px.
                assertNear(10f, monoNormalParagraph.getBoundingBox(0).width, 0.75f, "Mono Normal 'A' width")
                assertNear(20f, monoNormalParagraph.getBoundingBox(1).width, 0.75f, "Mono Normal '中' fallback width")
                assertNear(30f, monoNormalParagraph.maxIntrinsicWidth, 0.75f, "Mono Normal mixed width")

                // Sans Normal: 'A' = 1100/1000 * 20 = 22px, '中' = 1000/1000 * 20 = 20px, total = 42px.
                assertNear(22f, sansNormalParagraph.getBoundingBox(0).width, 0.75f, "Sans Normal 'A' width")
                assertNear(20f, sansNormalParagraph.getBoundingBox(1).width, 0.75f, "Sans Normal '中' width")
                assertNear(42f, sansNormalParagraph.maxIntrinsicWidth, 0.75f, "Sans Normal mixed width")

                // Mono Bold: 'A' = 700/1000 * 20 = 14px, '中' = 1150/1000 * 20 = 23px, total = 37px.
                assertNear(14f, monoBoldParagraph.getBoundingBox(0).width, 0.75f, "Mono Bold 'A' width")
                assertNear(23f, monoBoldParagraph.getBoundingBox(1).width, 0.75f, "Mono Bold '中' fallback width")
                assertNear(37f, monoBoldParagraph.maxIntrinsicWidth, 0.75f, "Mono Bold mixed width")

                val monoNormalPixels = rasterizeParagraph(monoNormalParagraph, 80, 40)
                val sansNormalPixels = rasterizeParagraph(sansNormalParagraph, 80, 40)
                val monoBoldPixels = rasterizeParagraph(monoBoldParagraph, 80, 40)

                val monoAInk = countLitPixels(monoNormalPixels, 0, 10)
                val monoCjkInk = countLitPixels(monoNormalPixels, 10, 32)
                val sansAInk = countLitPixels(sansNormalPixels, 0, 22)
                val monoNormalTotalInk = countLitPixels(monoNormalPixels, 0, 80)
                val monoBoldTotalInk = countLitPixels(monoBoldPixels, 0, 80)

                assertTrue(monoAInk > 0, "Mono Normal 'A' must paint visible pixels.")
                assertTrue(monoCjkInk > 0, "Mono Normal '中' fallback must paint visible pixels.")
                assertTrue(
                    sansAInk > monoAInk,
                    "Sans 'A' ($sansAInk px) must be wider/heavier than Mono 'A' ($monoAInk px).",
                )
                assertTrue(
                    monoBoldTotalInk > monoNormalTotalInk,
                    "Mono Bold ($monoBoldTotalInk px) must paint more ink than Mono Normal ($monoNormalTotalInk px).",
                )
            } finally {
                fixture.close()
            }
        }
    }

    @Test
    fun preparedTypefaceValidatesAllAliasesBeforeRegisteringAnyFaceAndRejectsEmptyOrBlank() = runTest {
        withContext(Dispatchers.Default) {
            ready()
            val fixture = ProbeFontFixture(ownerId = 3)
            try {
                val resolver = createFontFamilyResolver()

                val emptyPrepared = object : PreparedTypeface {
                    override val fontFamily: FontFamily? = null
                    override fun faces(weight: FontWeight, style: FontStyle): List<Pair<String, SkTypeface>> =
                        emptyList()
                }
                assertRejectedByPreparedTypeface {
                    resolver.resolve(FontFamily(emptyPrepared))
                }

                for (badAlias in listOf("", "   ", "\t\n")) {
                    val singleBlank = object : PreparedTypeface {
                        override val fontFamily: FontFamily? = null
                        override fun faces(weight: FontWeight, style: FontStyle): List<Pair<String, SkTypeface>> =
                            listOf(badAlias to fixture.mono400)
                    }
                    assertRejectedByPreparedTypeface {
                        resolver.resolve(FontFamily(singleBlank))
                    }
                }

                // First alias is valid (pointing to mono400 which lacks '中'), second alias is blank.
                // Validation must fail BEFORE registering the first alias into FontCache.
                val atomicAlias = "probe-atomic-fallback-alias"
                val partiallyInvalid = object : PreparedTypeface {
                    override val fontFamily: FontFamily? = null
                    override fun faces(weight: FontWeight, style: FontStyle): List<Pair<String, SkTypeface>> =
                        listOf(atomicAlias to fixture.mono400, "  \t " to fixture.cjk400)
                }
                assertRejectedByPreparedTypeface {
                    resolver.resolve(FontFamily(partiallyInvalid))
                }

                // Now register the SAME alias pointing to cjk400 as the fallback slot.
                // If partiallyInvalid had registered atomicAlias -> mono400 before throwing, FontCache.registered
                // would block re-registering cjk400 and '中' would fail to resolve from cjk400.
                val validFallback = object : PreparedTypeface {
                    override val fontFamily: FontFamily? = null
                    override fun faces(weight: FontWeight, style: FontStyle): List<Pair<String, SkTypeface>> =
                        listOf("probe-atomic-primary-mono" to fixture.mono400, atomicAlias to fixture.cjk400)
                }
                val validFamily = FontFamily(validFallback)
                val resolved = resolver.resolve(validFamily).value as FontLoadResult
                assertEquals(listOf("probe-atomic-primary-mono", atomicAlias), resolved.aliases)

                val paragraph = layoutParagraph("A中", validFamily, FontWeight.Normal, resolver)
                assertNear(10f, paragraph.getBoundingBox(0).width, 0.75f, "Primary mono 'A' width")
                assertNear(20f, paragraph.getBoundingBox(1).width, 0.75f, "Atomic fallback '中' width")
                assertNear(30f, paragraph.maxIntrinsicWidth, 0.75f, "Atomic fallback total width")
                val pixels = rasterizeParagraph(paragraph, 80, 40)
                assertTrue(countLitPixels(pixels, 10, 32) > 0, "Atomic fallback '中' must render ink.")
            } finally {
                fixture.close()
            }
        }
    }

    @Test
    fun preparedTypefaceHandlesDuplicateRegistrationAcrossWeightsFamiliesAndResolvers() = runTest {
        withContext(Dispatchers.Default) {
            ready()
            val fixture = ProbeFontFixture(ownerId = 4)
            try {
                val resolver1 = createFontFamilyResolver()
                // Medium, SemiBold, and Bold all reuse the exact same mono700 alias; sans and mono share cjk aliases.
                val sharedWeights = listOf(FontWeight.Normal, FontWeight.Medium, FontWeight.SemiBold, FontWeight.Bold)
                repeat(2) {
                    for (weight in sharedWeights) {
                        val sansRes = resolver1.resolve(fixture.sansFamily, weight).value as FontLoadResult
                        val monoRes = resolver1.resolve(fixture.monoFamily, weight).value as FontLoadResult
                        assertEquals(fixture.cjkAlias(weight.weight), sansRes.aliases.single())
                        assertEquals(fixture.cjkAlias(weight.weight), monoRes.aliases.last())
                    }
                }

                // Duplicate alias inside the same PreparedTypeface entry list must also succeed cleanly.
                val duplicateInList = object : PreparedTypeface {
                    override val fontFamily: FontFamily? = null
                    override fun faces(weight: FontWeight, style: FontStyle): List<Pair<String, SkTypeface>> =
                        listOf(
                            fixture.monoAlias(400) to fixture.mono400,
                            fixture.monoAlias(400) to fixture.mono400,
                            fixture.cjkAlias(400) to fixture.cjk400,
                        )
                }
                val dupResult = resolver1.resolve(FontFamily(duplicateInList)).value as FontLoadResult
                assertEquals(fixture.mono400.uniqueId, dupResult.typeface?.uniqueId)
                assertEquals(
                    listOf(fixture.monoAlias(400), fixture.monoAlias(400), fixture.cjkAlias(400)),
                    dupResult.aliases,
                )

                // A second independent FontFamily.Resolver must register the same aliases cleanly.
                val resolver2 = createFontFamilyResolver()
                val p1 = layoutParagraph("A中", fixture.monoFamily, FontWeight.Normal, resolver1)
                val p2 = layoutParagraph("A中", fixture.monoFamily, FontWeight.Normal, resolver2)
                assertNear(p1.maxIntrinsicWidth, p2.maxIntrinsicWidth, 0.01f, "Independent resolver width parity")
                assertTrue(countLitPixels(rasterizeParagraph(p2, 80, 40), 0, 80) > 0)
            } finally {
                fixture.close()
            }
        }
    }

    @Test
    fun preparedTypefaceSurvivesDataCloseAndFollowsSafeSceneDisposalAndOwnerIsolationOrder() = runTest {
        withContext(Dispatchers.Default) {
            ready()
            // 1. Verify ImageComposeScene unmount/close BEFORE closing unique Typeface instances.
            val fixture1 = ProbeFontFixture(ownerId = 5)
            val scene = ImageComposeScene(160, 60, coroutineContext = Dispatchers.Unconfined) {
                val resolver = LocalFontFamilyResolver.current
                Layout(
                    content = {},
                    modifier = Modifier.drawBehind {
                        val paragraph = Paragraph(
                            text = "A中",
                            style = TextStyle(
                                fontFamily = fixture1.monoFamily,
                                fontSize = 20.sp,
                                fontWeight = FontWeight.Bold,
                            ),
                            constraints = Constraints(maxWidth = 160),
                            density = Density(1f),
                            fontFamilyResolver = resolver,
                        )
                        drawIntoCanvas { canvas -> paragraph.paint(canvas, color = Color.Black) }
                    },
                ) { _, _ -> layout(160, 60) {} }
            }
            try {
                Snapshot.sendApplyNotifications()
                val snapshot = scene.render(16_666_667L)
                val bitmap = Bitmap()
                try {
                    bitmap.allocN32Pixels(snapshot.width, snapshot.height)
                    assertTrue(snapshot.readPixels(bitmap))
                    var lit = 0
                    for (y in 0 until bitmap.height) {
                        for (x in 0 until bitmap.width) {
                            if (bitmap.getAlphaf(x, y) > 0f) lit++
                        }
                    }
                    assertTrue(lit > 0, "ImageComposeScene must render visible text from PreparedTypeface.")
                } finally {
                    bitmap.close()
                    snapshot.close()
                }
            } finally {
                // Safe disposal order: unmount Compose scene first, then close unique Typeface wrappers once.
                scene.close()
                fixture1.close()
            }

            // 2. Verify monotonic owner ID alias isolation on a surviving FontFamily.Resolver.
            val survivingResolver = createFontFamilyResolver()
            val narrowBytes = buildMinimalTtf(
                familyName = "ProbeOwnerOne",
                weightClass = 400,
                glyphs = mapOf('A'.code to GlyphSpec(advance = 500, x0 = 60, y0 = 0, x1 = 440, y1 = 700)),
            )
            val wideBytes = buildMinimalTtf(
                familyName = "ProbeOwnerTwo",
                weightClass = 400,
                glyphs = mapOf('A'.code to GlyphSpec(advance = 1100, x0 = 50, y0 = 0, x1 = 1050, y1 = 700)),
            )
            val face1 = parseTypeface(narrowBytes)
            try {
                val owner1Family = FontFamily(object : PreparedTypeface {
                    override val fontFamily: FontFamily? = null
                    override fun faces(weight: FontWeight, style: FontStyle): List<Pair<String, SkTypeface>> =
                        listOf("kodex-owner-1-a" to face1)
                })
                val p1 = layoutParagraph("A", owner1Family, FontWeight.Normal, survivingResolver)
                assertNear(10f, p1.maxIntrinsicWidth, 0.75f, "Owner 1 narrow 'A'")
            } finally {
                face1.close()
            }

            val face2 = parseTypeface(wideBytes)
            try {
                val owner2Family = FontFamily(object : PreparedTypeface {
                    override val fontFamily: FontFamily? = null
                    override fun faces(weight: FontWeight, style: FontStyle): List<Pair<String, SkTypeface>> =
                        listOf("kodex-owner-2-a" to face2)
                })
                val p2 = layoutParagraph("A", owner2Family, FontWeight.Normal, survivingResolver)
                assertNear(22f, p2.maxIntrinsicWidth, 0.75f, "Owner 2 isolated wide 'A'")
                assertTrue(countLitPixels(rasterizeParagraph(p2, 60, 40), 0, 60) > 0)
            } finally {
                face2.close()
            }
        }
    }
}

private data class ShapedRun(
    val rangeBegin: Int,
    val rangeSize: Int,
    val typefaceUniqueId: Int?,
    val glyphs: List<Short>,
)

private fun shapeRuns(
    text: String,
    primaryFace: SkTypeface,
    faces: List<Pair<String, SkTypeface>>,
    fontSize: Float,
): List<ShapedRun> {
    val provider = TypefaceFontProviderWithFallback()
    for ((alias, face) in faces) {
        provider.registerTypeface(face, alias)
    }
    val fallbackMgr = FontMgrWithFallback(provider)
    val shaper = Shaper.make(fallbackMgr)
    val font = SkFont(primaryFace, fontSize)
    val collected = mutableListOf<ShapedRun>()
    try {
        val handler = object : RunHandler {
            override fun beginLine() = Unit
            override fun runInfo(info: RunInfo?) = Unit
            override fun commitRunInfo() = Unit
            override fun runOffset(info: RunInfo?): Point = Point(0f, 0f)
            override fun commitRun(
                info: RunInfo?,
                glyphs: ShortArray?,
                positions: Array<Point?>?,
                clusters: IntArray?,
            ) {
                val run = requireNotNull(info)
                val runFont = run.font
                val typefaceId = try {
                    val tf = runFont.typeface
                    try {
                        tf?.uniqueId
                    } finally {
                        tf?.close()
                    }
                } finally {
                    runFont.close()
                }
                collected += ShapedRun(
                    rangeBegin = run.rangeBegin,
                    rangeSize = run.rangeSize,
                    typefaceUniqueId = typefaceId,
                    glyphs = glyphs?.toList().orEmpty(),
                )
            }

            override fun commitLine() = Unit
        }
        shaper.shape(text, font, ShapingOptions.DEFAULT.withFontMgr(fallbackMgr), 400f, handler)
    } finally {
        font.close()
        shaper.close()
        fallbackMgr.close()
        provider.close()
    }
    return collected
}

private fun layoutParagraph(
    text: String,
    fontFamily: FontFamily,
    fontWeight: FontWeight,
    resolver: FontFamily.Resolver,
): Paragraph = Paragraph(
    text = text,
    style = TextStyle(
        fontFamily = fontFamily,
        fontWeight = fontWeight,
        fontSize = 20.sp,
    ),
    constraints = Constraints(maxWidth = 400),
    density = Density(1f),
    fontFamilyResolver = resolver,
)

private fun rasterizeParagraph(paragraph: Paragraph, width: Int, height: Int): ImageBitmap {
    val image = ImageBitmap(width, height)
    val canvas = Canvas(image)
    paragraph.paint(canvas, color = Color.Black)
    return image
}

private fun countLitPixels(image: ImageBitmap, startX: Int, endX: Int): Int {
    val pixels = image.toPixelMap()
    val fromX = startX.coerceIn(0, pixels.width)
    val toX = endX.coerceIn(fromX, pixels.width)
    var count = 0
    for (y in 0 until pixels.height) {
        for (x in fromX until toX) {
            if (pixels[x, y].alpha > 0f) count++
        }
    }
    return count
}

private fun assertRejectedByPreparedTypeface(block: () -> Unit) {
    // TypefaceRequestCache.runCached wraps adapter exceptions in IllegalStateException("Could not load font", cause).
    val thrown = assertFailsWith<Exception>(block = block)
    val root = when (thrown) {
        is IllegalArgumentException -> thrown
        is IllegalStateException -> thrown.cause
        else -> null
    }
    assertTrue(
        root is IllegalArgumentException,
        "Expected IllegalArgumentException (or IllegalStateException wrapping it), got: $thrown (cause=${thrown.cause})",
    )
}

private fun assertNear(expected: Float, actual: Float, tolerance: Float, label: String) {
    assertTrue(
        abs(expected - actual) <= tolerance,
        "$label: expected $expected +/- $tolerance, got $actual",
    )
}

private suspend fun ready() {
    val ready = CompletableDeferred<Unit>()
    onWasmReady { ready.complete(Unit) }
    withTimeout(10_000) { ready.await() }
}

private fun parseTypeface(ttfBytes: ByteArray): SkTypeface {
    val data = Data.makeFromBytes(ttfBytes)
    return try {
        checkNotNull(FontMgr.default.makeFromData(data, 0)) {
            "FontMgr.default.makeFromData returned null for valid minimal TTF."
        }
    } finally {
        data.close()
    }
}

private class ProbeFontFixture(private val ownerId: Int) : AutoCloseable {
    val mono400Bytes = buildMinimalTtf(
        familyName = "ProbeMono",
        weightClass = 400,
        glyphs = mapOf('A'.code to GlyphSpec(advance = 500, x0 = 60, y0 = 0, x1 = 440, y1 = 700)),
    )
    private val mono700Bytes = buildMinimalTtf(
        familyName = "ProbeMonoBold",
        weightClass = 700,
        glyphs = mapOf('A'.code to GlyphSpec(advance = 700, x0 = 40, y0 = 0, x1 = 660, y1 = 750)),
    )
    private val cjk400Bytes = buildMinimalTtf(
        familyName = "ProbeCjk400",
        weightClass = 400,
        glyphs = mapOf(
            'A'.code to GlyphSpec(advance = 1100, x0 = 50, y0 = 0, x1 = 1050, y1 = 700),
            '中'.code to GlyphSpec(advance = 1000, x0 = 100, y0 = 0, x1 = 900, y1 = 800),
        ),
    )
    private val cjk500Bytes = buildMinimalTtf(
        familyName = "ProbeCjk500",
        weightClass = 500,
        glyphs = mapOf(
            'A'.code to GlyphSpec(advance = 1150, x0 = 50, y0 = 0, x1 = 1100, y1 = 720),
            '中'.code to GlyphSpec(advance = 1050, x0 = 80, y0 = 0, x1 = 970, y1 = 820),
        ),
    )
    private val cjk600Bytes = buildMinimalTtf(
        familyName = "ProbeCjk600",
        weightClass = 600,
        glyphs = mapOf(
            'A'.code to GlyphSpec(advance = 1200, x0 = 50, y0 = 0, x1 = 1150, y1 = 740),
            '中'.code to GlyphSpec(advance = 1100, x0 = 70, y0 = 0, x1 = 1030, y1 = 840),
        ),
    )
    private val cjk700Bytes = buildMinimalTtf(
        familyName = "ProbeCjk700",
        weightClass = 700,
        glyphs = mapOf(
            'A'.code to GlyphSpec(advance = 1250, x0 = 50, y0 = 0, x1 = 1200, y1 = 760),
            '中'.code to GlyphSpec(advance = 1150, x0 = 60, y0 = 0, x1 = 1090, y1 = 860),
        ),
    )

    val mono400: SkTypeface = parseTypeface(mono400Bytes)
    val mono700: SkTypeface = parseTypeface(mono700Bytes)
    val cjk400: SkTypeface = parseTypeface(cjk400Bytes)
    val cjk500: SkTypeface = parseTypeface(cjk500Bytes)
    val cjk600: SkTypeface = parseTypeface(cjk600Bytes)
    val cjk700: SkTypeface = parseTypeface(cjk700Bytes)

    private val ownedFaces: List<SkTypeface> = listOf(mono400, mono700, cjk400, cjk500, cjk600, cjk700)

    fun monoAlias(weight: Int): String = "kodex-probe-$ownerId-mono-${if (weight <= 400) 400 else 700}"
    fun cjkAlias(weight: Int): String = "kodex-probe-$ownerId-cjk-${bucketWeight(weight)}"

    private fun bucketWeight(weight: Int): Int = when {
        weight <= 400 -> 400
        weight <= 500 -> 500
        weight <= 600 -> 600
        else -> 700
    }

    private val sansTable: Map<Int, List<Pair<String, SkTypeface>>> = mapOf(
        400 to listOf(cjkAlias(400) to cjk400),
        500 to listOf(cjkAlias(500) to cjk500),
        600 to listOf(cjkAlias(600) to cjk600),
        700 to listOf(cjkAlias(700) to cjk700),
    )

    private val monoTable: Map<Int, List<Pair<String, SkTypeface>>> = mapOf(
        400 to listOf(monoAlias(400) to mono400, cjkAlias(400) to cjk400),
        500 to listOf(monoAlias(700) to mono700, cjkAlias(500) to cjk500),
        600 to listOf(monoAlias(700) to mono700, cjkAlias(600) to cjk600),
        700 to listOf(monoAlias(700) to mono700, cjkAlias(700) to cjk700),
    )

    val preparedSans: PreparedTypeface = object : PreparedTypeface {
        override val fontFamily: FontFamily? = null
        override fun faces(weight: FontWeight, style: FontStyle): List<Pair<String, SkTypeface>> =
            sansTable.getValue(bucketWeight(weight.weight))
    }

    val preparedMono: PreparedTypeface = object : PreparedTypeface {
        override val fontFamily: FontFamily? = null
        override fun faces(weight: FontWeight, style: FontStyle): List<Pair<String, SkTypeface>> =
            monoTable.getValue(bucketWeight(weight.weight))
    }

    val sansFamily: FontFamily = FontFamily(preparedSans)
    val monoFamily: FontFamily = FontFamily(preparedMono)

    override fun close() {
        for (face in ownedFaces.asReversed()) {
            face.close()
        }
    }
}

private data class GlyphSpec(
    val advance: Int,
    val x0: Int,
    val y0: Int,
    val x1: Int,
    val y1: Int,
)

private class BigEndianBuffer {
    private var data = ByteArray(256)
    var size: Int = 0
        private set

    private fun ensure(extra: Int) {
        if (size + extra <= data.size) return
        var next = data.size
        while (next < size + extra) next *= 2
        data = data.copyOf(next)
    }

    fun writeByte(v: Int) {
        ensure(1)
        data[size++] = (v and 0xFF).toByte()
    }

    fun writeBytes(bytes: ByteArray) {
        ensure(bytes.size)
        bytes.copyInto(data, size)
        size += bytes.size
    }

    fun writeU16(v: Int) {
        ensure(2)
        data[size++] = ((v ushr 8) and 0xFF).toByte()
        data[size++] = (v and 0xFF).toByte()
    }

    fun writeI16(v: Int) = writeU16(v)

    fun writeU32(v: Long) {
        ensure(4)
        data[size++] = ((v ushr 24) and 0xFF).toByte()
        data[size++] = ((v ushr 16) and 0xFF).toByte()
        data[size++] = ((v ushr 8) and 0xFF).toByte()
        data[size++] = (v and 0xFF).toByte()
    }

    fun writeI64(v: Long) {
        writeU32(v ushr 32)
        writeU32(v and 0xFFFFFFFFL)
    }

    fun writeAscii(text: String) {
        for (c in text) writeByte(c.code)
    }

    fun pad4() {
        while (size % 4 != 0) writeByte(0)
    }

    fun toByteArray(): ByteArray = data.copyOf(size)
}

private fun sfntChecksum(bytes: ByteArray): Long {
    var total = 0u
    var offset = 0
    while (offset < bytes.size) {
        val b0 = (bytes[offset].toInt() and 0xFF) shl 24
        val b1 = if (offset + 1 < bytes.size) (bytes[offset + 1].toInt() and 0xFF) shl 16 else 0
        val b2 = if (offset + 2 < bytes.size) (bytes[offset + 2].toInt() and 0xFF) shl 8 else 0
        val b3 = if (offset + 3 < bytes.size) (bytes[offset + 3].toInt() and 0xFF) else 0
        total += (b0 or b1 or b2 or b3).toUInt()
        offset += 4
    }
    return total.toLong() and 0xFFFFFFFFL
}

private fun floorLog2(n: Int): Int {
    var power = 1
    var log = 0
    while (power * 2 <= n) {
        power *= 2
        log++
    }
    return log
}

private fun buildMinimalTtf(
    familyName: String,
    weightClass: Int,
    glyphs: Map<Int, GlyphSpec>,
): ByteArray {
    val sortedItems = glyphs.entries.sortedBy { it.key }
    val allSpecs = buildList {
        // Glyph 0: .notdef with distinct narrow outline.
        add(GlyphSpec(advance = 400, x0 = 40, y0 = 0, x1 = 360, y1 = 400))
        for (entry in sortedItems) add(entry.value)
    }
    val numGlyphs = allSpecs.size

    // glyf & loca (long 32-bit offsets)
    val glyfBuf = BigEndianBuffer()
    val locaOffsets = mutableListOf<Int>()
    for (spec in allSpecs) {
        locaOffsets += glyfBuf.size
        glyfBuf.writeI16(1)
        glyfBuf.writeI16(spec.x0)
        glyfBuf.writeI16(spec.y0)
        glyfBuf.writeI16(spec.x1)
        glyfBuf.writeI16(spec.y1)
        glyfBuf.writeU16(3)
        glyfBuf.writeU16(0)
        repeat(4) { glyfBuf.writeByte(0x01) }
        glyfBuf.writeI16(spec.x0)
        glyfBuf.writeI16(0)
        glyfBuf.writeI16(spec.x1 - spec.x0)
        glyfBuf.writeI16(0)
        glyfBuf.writeI16(spec.y0)
        glyfBuf.writeI16(spec.y1 - spec.y0)
        glyfBuf.writeI16(0)
        glyfBuf.writeI16(-(spec.y1 - spec.y0))
        glyfBuf.pad4()
    }
    locaOffsets += glyfBuf.size
    val glyf = glyfBuf.toByteArray()
    val loca = BigEndianBuffer().apply {
        for (offset in locaOffsets) writeU32(offset.toLong())
    }.toByteArray()

    // hmtx
    val hmtx = BigEndianBuffer().apply {
        for (spec in allSpecs) {
            writeU16(spec.advance)
            writeI16(spec.x0)
        }
    }.toByteArray()

    // cmap (format 4, platform 3 Windows / encoding 1 Unicode BMP)
    val segCount = sortedItems.size + 1
    val segCountX2 = segCount * 2
    val cmapEntrySelector = floorLog2(segCount)
    val cmapSearchRange = (1 shl cmapEntrySelector) * 2
    val cmapRangeShift = segCountX2 - cmapSearchRange
    val fmt4 = BigEndianBuffer().apply {
        writeU16(4)
        writeU16(0) // length patched below
        writeU16(0)
        writeU16(segCountX2)
        writeU16(cmapSearchRange)
        writeU16(cmapEntrySelector)
        writeU16(cmapRangeShift)
        for (entry in sortedItems) writeU16(entry.key)
        writeU16(0xFFFF)
        writeU16(0) // reservedPad
        for (entry in sortedItems) writeU16(entry.key)
        writeU16(0xFFFF)
        for ((index, entry) in sortedItems.withIndex()) {
            val glyphId = index + 1
            writeU16((glyphId - entry.key) and 0xFFFF)
        }
        writeU16(1)
        repeat(segCount) { writeU16(0) }
    }.toByteArray()
    fmt4[2] = ((fmt4.size ushr 8) and 0xFF).toByte()
    fmt4[3] = (fmt4.size and 0xFF).toByte()
    val cmap = BigEndianBuffer().apply {
        writeU16(0)
        writeU16(1)
        writeU16(3)
        writeU16(1)
        writeU32(12)
        writeBytes(fmt4)
    }.toByteArray()

    val maxX = allSpecs.maxOf { it.x1 }
    val maxY = allSpecs.maxOf { it.y1 }
    val maxAdvance = allSpecs.maxOf { it.advance }

    // head
    val head = BigEndianBuffer().apply {
        writeU32(0x00010000L)
        writeU32(0x00010000L)
        writeU32(0L) // checkSumAdjustment filled after assembling whole font
        writeU32(0x5F0F3CF5L)
        writeU16(0x000B)
        writeU16(1000)
        writeI64(0L)
        writeI64(0L)
        writeI16(0)
        writeI16(-200)
        writeI16(maxX)
        writeI16(maxY)
        writeU16(if (weightClass >= 700) 1 else 0)
        writeU16(8)
        writeI16(2)
        writeI16(1)
        writeI16(0)
    }.toByteArray()

    // hhea
    val hhea = BigEndianBuffer().apply {
        writeU32(0x00010000L)
        writeI16(800)
        writeI16(-200)
        writeI16(0)
        writeU16(maxAdvance)
        writeI16(0)
        writeI16(0)
        writeI16(maxX)
        writeI16(1)
        writeI16(0)
        writeI16(0)
        repeat(4) { writeI16(0) }
        writeI16(0)
        writeU16(numGlyphs)
    }.toByteArray()

    // maxp
    val maxp = BigEndianBuffer().apply {
        writeU32(0x00010000L)
        writeU16(numGlyphs)
        writeU16(4)
        writeU16(1)
        repeat(11) { writeU16(0) }
    }.toByteArray()

    // OS/2 (version 4)
    val firstCp = sortedItems.firstOrNull()?.key ?: 0x20
    val lastCp = sortedItems.lastOrNull()?.key ?: 0x20
    val os2 = BigEndianBuffer().apply {
        writeU16(4)
        writeI16(600)
        writeU16(weightClass)
        writeU16(5)
        writeU16(0)
        writeI16(650)
        writeI16(600)
        writeI16(0)
        writeI16(75)
        writeI16(650)
        writeI16(600)
        writeI16(0)
        writeI16(350)
        writeI16(50)
        writeI16(300)
        writeI16(0)
        repeat(10) { writeByte(0) }
        repeat(4) { writeU32(0L) }
        writeAscii("KDX ")
        writeU16(if (weightClass >= 700) 0x0020 else 0x0040)
        writeU16(firstCp)
        writeU16(lastCp)
        writeI16(800)
        writeI16(-200)
        writeI16(0)
        writeU16(800)
        writeU16(200)
        writeU32(1L)
        writeU32(0L)
        writeI16(500)
        writeI16(700)
        writeU16(0)
        writeU16(0x20)
        writeU16(0)
    }.toByteArray()

    // post (format 3.0)
    val post = BigEndianBuffer().apply {
        writeU32(0x00030000L)
        writeU32(0L)
        writeI16(-100)
        writeI16(50)
        repeat(5) { writeU32(0L) }
    }.toByteArray()

    // name
    val subfamily = if (weightClass >= 700) "Bold" else "Regular"
    val psName = familyName.replace(" ", "") + "-" + subfamily
    val nameEntries = listOf(
        1 to familyName,
        2 to subfamily,
        3 to "$familyName-$weightClass",
        4 to "$familyName $subfamily",
        5 to "Version 1.0",
        6 to psName,
    )
    val recordsBuf = BigEndianBuffer()
    val stringsBuf = BigEndianBuffer()
    for ((nameId, text) in nameEntries) {
        val startOffset = stringsBuf.size
        for (c in text) {
            stringsBuf.writeU16(c.code)
        }
        val length = stringsBuf.size - startOffset
        recordsBuf.writeU16(3)
        recordsBuf.writeU16(1)
        recordsBuf.writeU16(0x0409)
        recordsBuf.writeU16(nameId)
        recordsBuf.writeU16(length)
        recordsBuf.writeU16(startOffset)
    }
    val records = recordsBuf.toByteArray()
    val strings = stringsBuf.toByteArray()
    val nameTbl = BigEndianBuffer().apply {
        writeU16(0)
        writeU16(nameEntries.size)
        writeU16(6 + records.size)
        writeBytes(records)
        writeBytes(strings)
    }.toByteArray()

    val tables = listOf(
        "OS/2" to os2,
        "cmap" to cmap,
        "glyf" to glyf,
        "head" to head,
        "hhea" to hhea,
        "hmtx" to hmtx,
        "loca" to loca,
        "maxp" to maxp,
        "name" to nameTbl,
        "post" to post,
    ).sortedBy { it.first }

    val numTables = tables.size
    val entrySelector = floorLog2(numTables)
    val searchRange = (1 shl entrySelector) * 16
    val rangeShift = numTables * 16 - searchRange

    val out = BigEndianBuffer()
    out.writeU32(0x00010000L)
    out.writeU16(numTables)
    out.writeU16(searchRange)
    out.writeU16(entrySelector)
    out.writeU16(rangeShift)

    var dataOffset = 12 + numTables * 16
    var headOffset = -1
    val bodies = mutableListOf<ByteArray>()
    for ((tag, data) in tables) {
        if (tag == "head") headOffset = dataOffset
        out.writeAscii(tag)
        out.writeU32(sfntChecksum(data))
        out.writeU32(dataOffset.toLong())
        out.writeU32(data.size.toLong())
        val padded = BigEndianBuffer().apply {
            writeBytes(data)
            pad4()
        }.toByteArray()
        bodies += padded
        dataOffset += padded.size
    }
    for (body in bodies) out.writeBytes(body)

    val font = out.toByteArray()
    val adjustment = (0xB1B0AFBAu - sfntChecksum(font).toUInt()).toLong() and 0xFFFFFFFFL
    font[headOffset + 8] = ((adjustment ushr 24) and 0xFF).toByte()
    font[headOffset + 9] = ((adjustment ushr 16) and 0xFF).toByte()
    font[headOffset + 10] = ((adjustment ushr 8) and 0xFF).toByte()
    font[headOffset + 11] = (adjustment and 0xFF).toByte()
    return font
}
