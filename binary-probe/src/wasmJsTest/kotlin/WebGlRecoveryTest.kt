@file:OptIn(
    androidx.compose.ui.ExperimentalComposeUiApi::class,
    kotlin.js.ExperimentalWasmJsInterop::class,
)

package androidx.compose.ui.window

import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.draganddrop.DragAndDropTarget
import androidx.compose.ui.draganddrop.DragAndDropTargetModifierNode
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.events.EventTargetListener
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.node.DelegatingNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlin.js.JsAny
import kotlin.js.js
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.browser.document
import kotlinx.browser.window
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.jetbrains.skiko.SkiaLayer
import org.jetbrains.skiko.wasm.onWasmReady
import org.w3c.dom.HTMLCanvasElement
import org.w3c.dom.HTMLDivElement
import org.w3c.dom.HTMLElement
import org.w3c.dom.OPEN
import org.w3c.dom.ShadowRootInit
import org.w3c.dom.ShadowRootMode
import org.w3c.dom.events.Event

class WebGlRecoveryTest {

    @Test
    fun lossIsCancelledAndCollectorSurvives() = runTest {
        withContext(Dispatchers.Default) {
            awaitSkikoReady()

            // Part 1: S1 loss is defaultPrevented, restore recovers pixels, and sizeFlow collector survives subsequent resize.
            val observedDensity = mutableStateOf(Density(1f))
            val observedWindowPx = mutableStateOf(IntSize.Zero)
            val observedWindowDp = mutableStateOf(DpSize.Zero)
            val fixture = WebGlWindowFixture.create(widthPx = 240, heightPx = 160) {
                observedDensity.value = LocalDensity.current
                observedWindowPx.value = LocalWindowInfo.current.containerSize
                observedWindowDp.value = LocalWindowInfo.current.containerDpSize
                MarkerQuadrants(accentColor = COLOR_ACCENT_0)
            }
            try {
                val initialFrame = fixture.awaitNextPixelFrame()
                fixture.assertMarkerPixels(initialFrame, expectedW = 240, expectedH = 160, expectedAccent = COLOR_ACCENT_0)
                val gl = fixture.requireWebGl2()
                val ext = fixture.requireLoseContextExtension(gl)

                var observedLostEvent = false
                var lostDefaultPrevented = false
                val lostProbeCleanup = addBubbleListener(fixture.canvas, "webglcontextlost") { event ->
                    observedLostEvent = true
                    lostDefaultPrevented = event.defaultPrevented
                }
                try {
                    loseWebGlContext(ext)
                    awaitCondition(5_000) {
                        observedLostEvent &&
                            fixture.window.currentSurfaceState == WebGlSurfaceState.ContextLost &&
                            glIsContextLost(gl)
                    }
                    assertTrue(lostDefaultPrevented, "webglcontextlost must be defaultPrevented.")
                    assertEquals(0, fixture.failureEvents.size)

                    val restoreRenderBefore = fixture.window.sceneRenderCount
                    restoreWebGlContext(ext)
                    awaitCondition(5_000) {
                        fixture.window.currentSurfaceState == WebGlSurfaceState.Ready &&
                            !fixture.window.hasActiveRecoveryCycle &&
                            fixture.window.sceneRenderCount > restoreRenderBefore
                    }
                    val restoredFrame = fixture.latestPixelFrame
                    assertNotNull(restoredFrame, "Expected same-frame pixel readback after restore.")
                    fixture.assertMarkerPixels(restoredFrame, expectedW = 240, expectedH = 160, expectedAccent = COLOR_ACCENT_0)

                    // Subsequent resize must work without rangeMin or collector death.
                    val afterResizeBefore = fixture.window.sceneRenderCount
                    fixture.setContainerCssSize(300, 180)
                    awaitCondition(5_000) {
                        fixture.window.sceneRenderCount > afterResizeBefore &&
                            fixture.latestPixelFrame?.width == 300 &&
                            fixture.latestPixelFrame?.height == 180
                    }
                    val resizedFrame = requireNotNull(fixture.latestPixelFrame)
                    fixture.assertMarkerPixels(resizedFrame, expectedW = 300, expectedH = 180, expectedAccent = COLOR_ACCENT_0)
                    assertEquals(IntSize(300, 180), observedWindowPx.value)
                    assertEquals(DpSize(300.dp, 180.dp), observedWindowDp.value)
                    fixture.assertNoUncaughtErrors()
                    assertEquals(0, fixture.failureEvents.size)
                } finally {
                    invokeCleanup(lostProbeCleanup)
                }
            } finally {
                fixture.dispose()
            }

            // Part 2: Without restore, visible positive-size 5s watchdog fires once with context-timeout.
            val timeoutFixture = WebGlWindowFixture.create(widthPx = 200, heightPx = 140) {
                MarkerQuadrants(accentColor = COLOR_ACCENT_0)
            }
            try {
                val frame = timeoutFixture.awaitNextPixelFrame()
                timeoutFixture.assertMarkerPixels(frame, expectedW = 200, expectedH = 140, expectedAccent = COLOR_ACCENT_0)
                val gl = timeoutFixture.requireWebGl2()
                val ext = timeoutFixture.requireLoseContextExtension(gl)

                val lostAtMs = perfNowMs()
                loseWebGlContext(ext)
                awaitCondition(5_000) {
                    timeoutFixture.window.currentSurfaceState == WebGlSurfaceState.ContextLost
                }

                // After ~1.2s, must still be waiting within the 5s budget.
                delay(1_200)
                assertEquals(WebGlSurfaceState.ContextLost, timeoutFixture.window.currentSurfaceState)
                assertEquals(0, timeoutFixture.failureEvents.size)

                // Wait for the real 5s visible positive-size watchdog to expire.
                awaitCondition(8_000) {
                    timeoutFixture.window.currentSurfaceState == WebGlSurfaceState.Unrecoverable &&
                        timeoutFixture.failureEvents.isNotEmpty()
                }
                val elapsedMs = perfNowMs() - lostAtMs
                assertTrue(elapsedMs >= 4_500.0, "Expected >=4.5s visible watchdog before Unrecoverable, got ${elapsedMs}ms")
                assertEquals(1, timeoutFixture.failureEvents.size, "Must emit exactly one termination event.")
                assertEquals("context-timeout", timeoutFixture.failureEvents.single().reason)
                assertTrue(
                    timeoutFixture.failureEvents.single().canvasInComposedPath,
                    "compose-web-renderer-failed must cross open shadow boundary with canvas in composedPath().",
                )

                // Late duplicate webglcontextlost in Unrecoverable stays harmless and emits no second failure.
                var latePrevented = false
                val lateCleanup = addBubbleListener(timeoutFixture.canvas, "webglcontextlost") { evt ->
                    latePrevented = evt.defaultPrevented
                }
                try {
                    dispatchCancelableEvent(timeoutFixture.canvas, "webglcontextlost")
                    assertTrue(latePrevented, "Late webglcontextlost in Unrecoverable should remain preventDefaulted.")
                    delay(100)
                    assertEquals(1, timeoutFixture.failureEvents.size)
                } finally {
                    invokeCleanup(lateCleanup)
                }
                timeoutFixture.assertNoUncaughtErrors()
            } finally {
                timeoutFixture.dispose()
            }
        }
    }

    @Test
    fun sameSizeRestoreRebinds() = runTest {
        withContext(Dispatchers.Default) {
            awaitSkikoReady()

            val fixture = WebGlWindowFixture.create(widthPx = 240, heightPx = 160) {
                MarkerQuadrants(accentColor = COLOR_ACCENT_0)
            }
            try {
                val initialFrame = fixture.awaitNextPixelFrame()
                fixture.assertMarkerPixels(initialFrame, expectedW = 240, expectedH = 160, expectedAccent = COLOR_ACCENT_0)
                val gl = fixture.requireWebGl2()
                val ext = fixture.requireLoseContextExtension(gl)
                val initialAttaches = fixture.window.attachAttemptCount
                assertEquals(1, initialAttaches)

                // 1. Same-size restore without any input or resize, plus duplicate lost & pre-commit restored events.
                loseWebGlContext(ext)
                awaitCondition(5_000) { fixture.window.currentSurfaceState == WebGlSurfaceState.ContextLost }

                // Duplicate lost event must not attach or reset.
                var dupLostPrevented = false
                val dupLostCleanup = addBubbleListener(fixture.canvas, "webglcontextlost") { evt ->
                    dupLostPrevented = evt.defaultPrevented
                }
                try {
                    dispatchCancelableEvent(fixture.canvas, "webglcontextlost")
                    assertTrue(dupLostPrevented)
                    assertEquals(initialAttaches, fixture.window.attachAttemptCount)
                } finally {
                    invokeCleanup(dupLostCleanup)
                }

                // Restore + pre-commit duplicate restored while in Restoring must merge into exactly ONE attach.
                var injectedDupRestore = false
                val dupRestoreCleanup = addBubbleListener(fixture.canvas, "webglcontextrestored") { _ ->
                    if (!injectedDupRestore && fixture.window.currentSurfaceState == WebGlSurfaceState.Restoring) {
                        injectedDupRestore = true
                        dispatchSimpleEvent(fixture.canvas, "webglcontextrestored")
                    }
                }
                try {
                    val rendersBefore = fixture.window.sceneRenderCount
                    restoreWebGlContext(ext)
                    awaitCondition(5_000) {
                        fixture.window.currentSurfaceState == WebGlSurfaceState.Ready &&
                            !fixture.window.hasActiveRecoveryCycle &&
                            fixture.window.sceneRenderCount > rendersBefore
                    }
                    assertTrue(injectedDupRestore, "Pre-commit duplicate webglcontextrestored should have fired during Restoring.")
                    assertEquals(initialAttaches + 1, fixture.window.attachAttemptCount, "Same-size restore with pre-commit duplicate must attach exactly once.")
                    assertEquals(0, glGetError(gl), "No residual GL error after same-size rebind.")
                    fixture.assertMarkerPixels(requireNotNull(fixture.latestPixelFrame), 240, 160, COLOR_ACCENT_0)
                } finally {
                    invokeCleanup(dupRestoreCleanup)
                }

                // 2. Post-commit orphan webglcontextrestored BEFORE confirmRaf finishes must NOT be swallowed.
                val beforeOrphanAttaches = fixture.window.attachAttemptCount
                var orphanInjected = false
                fixture.extraFrameHook = { _, _ ->
                    if (!orphanInjected &&
                        fixture.window.currentSurfaceState == WebGlSurfaceState.Ready &&
                        fixture.window.hasActiveRecoveryCycle
                    ) {
                        orphanInjected = true
                        dispatchSimpleEvent(fixture.canvas, "webglcontextrestored")
                    }
                }
                loseWebGlContext(ext)
                awaitCondition(5_000) { fixture.window.currentSurfaceState == WebGlSurfaceState.ContextLost }
                restoreWebGlContext(ext)
                awaitCondition(5_000) {
                    orphanInjected &&
                        fixture.window.attachAttemptCount == beforeOrphanAttaches + 2 &&
                        fixture.window.currentSurfaceState == WebGlSurfaceState.Ready &&
                        !fixture.window.hasActiveRecoveryCycle
                }
                fixture.extraFrameHook = null
                fixture.assertMarkerPixels(requireNotNull(fixture.latestPixelFrame), 240, 160, COLOR_ACCENT_0)

                // 3. Poll-detected silent loss BEFORE confirmRaf completes (without webglcontextlost event) still rebinds.
                val beforePollAttaches = fixture.window.attachAttemptCount
                var simulatedPollLoss = false
                var restorePollOverride: JsAny? = null
                fixture.extraFrameHook = { _, _ ->
                    if (!simulatedPollLoss &&
                        fixture.window.currentSurfaceState == WebGlSurfaceState.Ready &&
                        fixture.window.hasActiveRecoveryCycle
                    ) {
                        simulatedPollLoss = true
                        var returnLostCount = 2
                        restorePollOverride = overrideIsContextLost(gl) {
                            if (returnLostCount > 0) {
                                returnLostCount--
                                true
                            } else {
                                false
                            }
                        }
                    }
                }
                try {
                    loseWebGlContext(ext)
                    awaitCondition(5_000) { fixture.window.currentSurfaceState == WebGlSurfaceState.ContextLost }
                    restoreWebGlContext(ext)
                    awaitCondition(6_000) {
                        simulatedPollLoss &&
                            fixture.window.attachAttemptCount == beforePollAttaches + 2 &&
                            fixture.window.currentSurfaceState == WebGlSurfaceState.Ready &&
                            !fixture.window.hasActiveRecoveryCycle
                    }
                    fixture.assertMarkerPixels(requireNotNull(fixture.latestPixelFrame), 240, 160, COLOR_ACCENT_0)
                    fixture.assertNoUncaughtErrors()
                    assertEquals(0, fixture.failureEvents.size)
                } finally {
                    fixture.extraFrameHook = null
                    restorePollOverride?.let(::invokeCleanup)
                }
            } finally {
                fixture.dispose()
            }
        }
    }

    @Test
    fun fiveRecoveriesKeepPixels() = runTest {
        withContext(Dispatchers.Default) {
            awaitSkikoReady()

            val clickCount = mutableIntStateOf(0)
            val accentColors = listOf(
                COLOR_ACCENT_0,
                COLOR_ACCENT_1,
                COLOR_ACCENT_2,
                COLOR_ACCENT_3,
                COLOR_ACCENT_4,
                COLOR_ACCENT_5,
            )
            val fixture = WebGlWindowFixture.create(widthPx = 240, heightPx = 160) {
                val accent = accentColors[clickCount.intValue % accentColors.size]
                MarkerQuadrants(
                    accentColor = accent,
                    modifier = Modifier.pointerInput(Unit) {
                        awaitPointerEventScope {
                            while (true) {
                                val evt = awaitPointerEvent()
                                if (evt.type == PointerEventType.Press) {
                                    clickCount.intValue++
                                }
                            }
                        }
                    },
                )
            }
            try {
                val baseline = fixture.awaitNextPixelFrame()
                fixture.assertMarkerPixels(baseline, 240, 160, accentColors[0])
                val gl = fixture.requireWebGl2()
                assertEquals(1, fixture.window.attachAttemptCount)
                val heapBeforeRecoveries = readUsedJsHeapBytes()

                // 5 consecutive real lost/restored rounds with pixel & click interactivity verification.
                for (round in 1..5) {
                    val ext = fixture.requireLoseContextExtension(gl)
                    loseWebGlContext(ext)
                    awaitCondition(5_000) { fixture.window.currentSurfaceState == WebGlSurfaceState.ContextLost }

                    val rendersBefore = fixture.window.sceneRenderCount
                    restoreWebGlContext(ext)
                    awaitCondition(5_000) {
                        fixture.window.currentSurfaceState == WebGlSurfaceState.Ready &&
                            !fixture.window.hasActiveRecoveryCycle &&
                            fixture.window.sceneRenderCount > rendersBefore
                    }
                    assertEquals(1 + round, fixture.window.attachAttemptCount, "Round $round attach count")
                    fixture.assertMarkerPixels(
                        requireNotNull(fixture.latestPixelFrame),
                        240,
                        160,
                        accentColors[(round - 1) % accentColors.size],
                    )

                    // Prove scene interactivity survives recovery via real mouse pointerdown/up on canvas.
                    val clicksBefore = clickCount.intValue
                    val rendersBeforeClick = fixture.window.sceneRenderCount
                    dispatchMousePointer(fixture.canvas, "pointerdown", offsetX = 120.0, offsetY = 80.0, buttons = 1)
                    dispatchMousePointer(fixture.canvas, "pointerup", offsetX = 120.0, offsetY = 80.0, buttons = 0)
                    awaitCondition(5_000) {
                        clickCount.intValue == clicksBefore + 1 &&
                            fixture.window.sceneRenderCount > rendersBeforeClick
                    }
                    fixture.assertMarkerPixels(
                        requireNotNull(fixture.latestPixelFrame),
                        240,
                        160,
                        accentColors[round % accentColors.size],
                    )
                }
                val heapAfterRecoveries = readUsedJsHeapBytes()

                // Compare against 5 normal healthy resizes (total attaches must match exact 1 + L + R = 11).
                val resizeBoxes = listOf(250 to 164, 260 to 168, 270 to 172, 250 to 164, 240 to 160)
                for ((w, h) in resizeBoxes) {
                    fixture.setContainerCssSize(w, h)
                    awaitCondition(5_000) {
                        fixture.latestPixelFrame?.width == w && fixture.latestPixelFrame?.height == h
                    }
                }
                val heapAfterResizes = readUsedJsHeapBytes()
                assertEquals(1 + 5 + 5, fixture.window.attachAttemptCount, "Expected exact 1 + L(5) + R(5) attaches.")
                fixture.assertMarkerPixels(
                    requireNotNull(fixture.latestPixelFrame),
                    240,
                    160,
                    accentColors[5 % accentColors.size],
                )
                fixture.assertNoUncaughtErrors()
                assertEquals(0, fixture.failureEvents.size)
                println(
                    "fiveRecoveriesKeepPixels: attaches=${fixture.window.attachAttemptCount}, " +
                        "heapBefore=$heapBeforeRecoveries, heapAfter5Recoveries=$heapAfterRecoveries, " +
                        "heapAfter5Resizes=$heapAfterResizes",
                )
            } finally {
                fixture.dispose()
            }
        }
    }

    @Test
    fun lostResizeUsesLatestBox() = runTest {
        withContext(Dispatchers.Default) {
            awaitSkikoReady()

            // Part A: Resize + DPR switch during ContextLost (including pre-event isContextLost detection,
            // WebDragAndDropManager & touch coordinate scaling at new DPR, and post-recovery resize).
            var currentDpr = 1.0
            val restoreDpr = overrideDevicePixelRatio { currentDpr }
            val touchPositions = mutableListOf<Offset>()
            val dragPositions = mutableListOf<Offset>()
            val fixtureA = WebGlWindowFixture.create(widthPx = 240, heightPx = 160) {
                MarkerQuadrants(
                    accentColor = COLOR_ACCENT_0,
                    modifier = Modifier
                        .pointerInput(Unit) {
                            awaitPointerEventScope {
                                while (true) {
                                    val evt = awaitPointerEvent()
                                    if (evt.type == PointerEventType.Press) {
                                        evt.changes.firstOrNull()?.let { touchPositions += it.position }
                                    }
                                }
                            }
                        }
                        .then(
                            DragTargetTestElement(
                                onMovedPos = { dragPositions += it },
                            ),
                        ),
                )
            }
            try {
                val initFrame = fixtureA.awaitNextPixelFrame()
                fixtureA.assertMarkerPixels(initFrame, 240, 160, COLOR_ACCENT_0)
                assertEquals(Density(1f, 1f), fixtureA.window.currentDensity, "Initial DPR before loss")
                val gl = fixtureA.requireWebGl2()
                val ext = fixtureA.requireLoseContextExtension(gl)
                val attachesBeforeLoss = fixtureA.window.attachAttemptCount

                // Simulate isContextLost() == true BEFORE webglcontextlost event arrives, then resize.
                val restorePreEventLoss = overrideIsContextLost(gl) { true }
                try {
                    val rendersBeforePreEventResize = fixtureA.window.sceneRenderCount
                    fixtureA.setContainerCssSize(190, 140)
                    awaitCondition(5_000) {
                        fixtureA.window.currentSurfaceState == WebGlSurfaceState.ContextLost
                    }
                    assertEquals(attachesBeforeLoss, fixtureA.window.attachAttemptCount, "Pre-event loss must block attach")
                    assertEquals(rendersBeforePreEventResize, fixtureA.window.sceneRenderCount, "Pre-event loss must block render")
                } finally {
                    invokeCleanup(restorePreEventLoss)
                }

                // Now trigger real WebGL loss and perform multiple conflicting rotation-style resizes + DPR 1.0 -> 2.0.
                fixtureA.loseAndAwaitDispatch(gl, ext, "resize after pre-event loss")

                val rendersDuringLossStart = fixtureA.window.sceneRenderCount
                fixtureA.setContainerCssSize(160, 240)
                delay(40)
                fixtureA.setContainerCssSize(320, 120)
                delay(40)
                currentDpr = 2.0
                fixtureA.setContainerCssSize(280, 180)
                dispatchSimpleEvent(window, "resize")
                delay(120)

                assertEquals(attachesBeforeLoss, fixtureA.window.attachAttemptCount, "Zero attaches allowed during ContextLost.")
                assertEquals(rendersDuringLossStart, fixtureA.window.sceneRenderCount, "Zero scene renders allowed during ContextLost.")

                // Restore: must commit ONLY the final box (280x180 @ DPR 2.0 => 560x360 backing).
                val beforeRestore = fixtureA.latestPixelFrame?.renderSeq ?: initFrame.renderSeq
                restoreWebGlContext(ext)
                val restored = fixtureA.awaitNextPixelFrame(5_000, beforeRestore, "DPR 2 restore") { frame ->
                    fixtureA.window.currentSurfaceState == WebGlSurfaceState.Ready &&
                        !fixtureA.window.hasActiveRecoveryCycle &&
                        frame.width == 560 && frame.height == 360
                }
                assertEquals(attachesBeforeLoss + 1, fixtureA.window.attachAttemptCount, "Only the final box should attach")
                assertEquals(Density(2f, 1f), fixtureA.window.currentDensity, "DPR after restoring the final box")
                fixtureA.assertMarkerPixels(restored, 560, 360, COLOR_ACCENT_0)

                // Verify touch pointer conversion AND WebDragAndDropManager use the updated DPR = 2.0 (not stale 1.0).
                val rect = fixtureA.canvas.getBoundingClientRect()
                dispatchTouchPointer(
                    fixtureA.canvas,
                    "pointerdown",
                    pointerId = 7,
                    clientX = rect.left + 50.0,
                    clientY = rect.top + 40.0,
                )
                dispatchTouchPointer(
                    fixtureA.canvas,
                    "pointerup",
                    pointerId = 7,
                    clientX = rect.left + 50.0,
                    clientY = rect.top + 40.0,
                )
                assertTrue(touchPositions.isNotEmpty(), "Expected touch pointerdown to reach Compose.")
                assertNearFloat(100f, touchPositions.last().x, 1.5f, "Touch X at DPR 2.0")
                assertNearFloat(80f, touchPositions.last().y, 1.5f, "Touch Y at DPR 2.0")

                dispatchDragEvent(fixtureA.canvas, "dragenter", offsetX = 50.0, offsetY = 40.0)
                dispatchDragEvent(fixtureA.canvas, "dragover", offsetX = 60.0, offsetY = 45.0)
                assertTrue(dragPositions.isNotEmpty(), "Expected WebDragAndDropManager dragover to reach DragAndDropTarget.")
                assertNearFloat(120f, dragPositions.last().x, 1.5f, "Drag X at DPR 2.0")
                assertNearFloat(90f, dragPositions.last().y, 1.5f, "Drag Y at DPR 2.0")

                // Another resize after recovery continues working at DPR 2.0.
                val beforeResize = requireNotNull(fixtureA.latestPixelFrame).renderSeq
                fixtureA.setContainerCssSize(220, 150)
                val resized = fixtureA.awaitNextPixelFrame(5_000, beforeResize, "post-restore resize") {
                    it.width == 440 && it.height == 300
                }
                fixtureA.assertMarkerPixels(resized, 440, 300, COLOR_ACCENT_0)

                // Part B1: Healthy standalone ResizeObserver drag during active confirm cycle must render intermediate frames
                // and complete confirm without starving or triggering 5s watchdog.
                dispatchSimpleEvent(document, "visibilitychange")
                assertTrue(fixtureA.window.hasActiveRecoveryCycle, "Foreground wake should arm bounded confirm cycle.")
                val rendersBeforeDrag = fixtureA.window.sceneRenderCount
                val dragWidths = listOf(224, 228, 232, 236, 240, 244)
                for (w in dragWidths) {
                    // Pure CSS change observed ONLY by ResizeObserver (no window resize event).
                    fixtureA.setContainerCssSize(w, 150)
                    awaitNextAnimationFrame()
                }
                fixtureA.awaitNextPixelFrame(5_000, resized.renderSeq, "B1 ResizeObserver drag") { frame ->
                    !fixtureA.window.hasActiveRecoveryCycle &&
                        frame.width == 488 && frame.height == 300
                }
                assertTrue(
                    fixtureA.window.sceneRenderCount > rendersBeforeDrag + 1,
                    "B1 must render intermediate frames: before=$rendersBeforeDrag, after=${fixtureA.window.sceneRenderCount}",
                )
                assertEquals(WebGlSurfaceState.Ready, fixtureA.window.currentSurfaceState, "B1 after drag")
                assertEquals(0, fixtureA.failureEvents.size, "B1 renderer failures: ${fixtureA.failureEvents}")
                fixtureA.assertNoUncaughtErrors()
            } catch (failure: Throwable) {
                fixtureA.reportFailure("lostResizeUsesLatestBox A/B1", failure)
            } finally {
                fixtureA.dispose()
                invokeCleanup(restoreDpr)
            }

            // Part B2: In-flight frame a -> b -> a rebound accompanied by an invalidation and zero subsequent input
            // must unseal swap task, perform zero redundant attachTo, and flush the dirty invalidation.
            val manualState = ManualWindowState()
            val accentState = mutableStateOf(COLOR_ACCENT_0)
            val fixtureB = WebGlWindowFixture.create(widthPx = 220, heightPx = 150, customState = manualState) {
                MarkerQuadrants(accentColor = accentState.value)
            }
            try {
                val a = IntSize(220, 150)
                val b = IntSize(260, 170)
                manualState.emit(a)
                val baseFrame = fixtureB.awaitNextPixelFrame()
                fixtureB.assertMarkerPixels(baseFrame, 220, 150, COLOR_ACCENT_0)
                val attachesBeforeRebound = fixtureB.window.attachAttemptCount

                // Anchor the rebound to F's flush. Deliver B and A in one collector turn, then
                // invalidate before the swap macrotask queued by B can run.
                var reboundSeq: Long? = null
                fixtureB.extraFrameHook = { gen, seq ->
                    val frame = fixtureB.latestPixelFrame
                    if (gen == baseFrame.generation && seq > baseFrame.renderSeq &&
                        frame != null && frame.renderSeq == seq && rgbNear(frame.center, COLOR_ACCENT_1)
                    ) {
                        fixtureB.extraFrameHook = null
                        manualState.emitBatch(listOf(b, a)) {
                            reboundSeq = seq
                            accentState.value = COLOR_ACCENT_2
                            Snapshot.sendApplyNotifications()
                        }
                    }
                }
                accentState.value = COLOR_ACCENT_1
                Snapshot.sendApplyNotifications()

                // Provide ZERO further input; dirty invalidation must still flush with accent == COLOR_ACCENT_2.
                val rebound = fixtureB.awaitNextPixelFrame(5_000, baseFrame.renderSeq, "B2 dirty rebound") { f ->
                    val seq = reboundSeq
                    seq != null && f.renderSeq > seq && f.width == 220 && f.height == 150 && rgbNear(f.center, COLOR_ACCENT_2)
                }
                assertEquals(listOf(a, b, a), manualState.collectedSizes, "B2 must deliver both B and A to the window in order")
                assertEquals(
                    attachesBeforeRebound,
                    fixtureB.window.attachAttemptCount,
                    "a -> b -> a rebound must not trigger redundant attachTo.",
                )
                fixtureB.assertMarkerPixels(rebound, 220, 150, COLOR_ACCENT_2)
                assertEquals(0, fixtureB.failureEvents.size, "B2 renderer failures: ${fixtureB.failureEvents}")
                fixtureB.assertNoUncaughtErrors()
            } catch (failure: Throwable) {
                fixtureB.reportFailure("B2 collected=${manualState.collectedSizes}", failure)
            } finally {
                fixtureB.dispose()
            }
        }
    }

    @Test
    fun visibleAndPageShowRedraw() = runTest {
        withContext(Dispatchers.Default) {
            awaitSkikoReady()

            var simulatedVisibility = "visible"
            val restoreVisibility = overrideDocumentVisibilityState { simulatedVisibility }
            var observedLifecycle: Lifecycle? = null
            val fixture = WebGlWindowFixture.create(widthPx = 240, heightPx = 160) {
                observedLifecycle = LocalLifecycleOwner.current.lifecycle
                MarkerQuadrants(accentColor = COLOR_ACCENT_0)
            }
            try {
                val initFrame = fixture.awaitNextPixelFrame()
                fixture.assertMarkerPixels(initFrame, 240, 160, COLOR_ACCENT_0)
                val gl = fixture.requireWebGl2()
                val attachesAtStart = fixture.window.attachAttemptCount
                val lifecycle = assertNotNull(observedLifecycle, "Expected LocalLifecycleOwner on the initial frame")

                suspend fun checkRedraw(stage: String, expectedAttaches: Int, trigger: () -> Unit) {
                    val rendersBefore = fixture.window.sceneRenderCount
                    val previousSeq = requireNotNull(fixture.latestPixelFrame).renderSeq
                    trigger()
                    val frame = fixture.awaitNextPixelFrame(5_000, previousSeq, stage) {
                        fixture.window.sceneRenderCount > rendersBefore &&
                            fixture.window.currentSurfaceState == WebGlSurfaceState.Ready &&
                            !fixture.window.hasActiveRecoveryCycle
                    }
                    assertEquals(expectedAttaches, fixture.window.attachAttemptCount, "$stage: unexpected rebuild count")
                    fixture.assertMarkerPixels(frame, 240, 160, COLOR_ACCENT_0)
                }

                // 1. Healthy document visibilitychange hidden -> visible forces redraw & bounded confirm with zero rebuild.
                simulatedVisibility = "hidden"
                dispatchSimpleEvent(document, "visibilitychange")
                assertEquals(Lifecycle.State.CREATED, lifecycle.currentState, "visibilitychange(hidden) must stop lifecycle")

                checkRedraw("healthy visibility wake", attachesAtStart) {
                    simulatedVisibility = "visible"
                    dispatchSimpleEvent(document, "visibilitychange")
                    assertEquals(Lifecycle.State.STARTED, lifecycle.currentState, "visibilitychange(visible) must start lifecycle")
                    assertTrue(fixture.window.hasActiveRecoveryCycle, "visibilitychange(visible) must start bounded confirm.")
                }

                // 2. Healthy pageshow with persisted = false and persisted = true.
                for (persisted in listOf(false, true)) {
                    dispatchPageTransition(window, "pagehide", persisted)
                    checkRedraw("healthy pageshow(persisted=$persisted)", attachesAtStart) {
                        dispatchPageTransition(window, "pageshow", persisted)
                    }
                }

                // 3. Restoring -> Ready hidden BEFORE confirmRaf completes, then back to visible: must re-arm & succeed.
                val ext = fixture.requireLoseContextExtension(gl)
                fixture.loseAndAwaitDispatch(gl, ext, "visible loss before confirm")
                val beforeRestore = requireNotNull(fixture.latestPixelFrame).renderSeq
                var hiddenSeq: Long? = null
                fixture.extraFrameHook = { gen, seq ->
                    if (gen == fixture.window.currentSurfaceGeneration && seq > beforeRestore &&
                        fixture.latestPixelFrame?.renderSeq == seq &&
                        fixture.window.currentSurfaceState == WebGlSurfaceState.Ready &&
                        fixture.window.hasActiveRecoveryCycle
                    ) {
                        fixture.extraFrameHook = null
                        hiddenSeq = seq
                        simulatedVisibility = "hidden"
                        dispatchSimpleEvent(document, "visibilitychange")
                    }
                }
                restoreWebGlContext(ext)
                val hiddenFrame = fixture.awaitNextPixelFrame(5_000, beforeRestore, "hide before confirm") {
                    it.renderSeq == hiddenSeq
                }
                fixture.assertMarkerPixels(hiddenFrame, 240, 160, COLOR_ACCENT_0)
                delay(250)
                assertTrue(fixture.window.hasActiveRecoveryCycle, "Cycle must remain paused while hidden.")
                assertEquals(WebGlSurfaceState.Ready, fixture.window.currentSurfaceState, "Restored surface while hidden")

                checkRedraw("resume paused confirm", attachesAtStart + 1) {
                    simulatedVisibility = "visible"
                    dispatchSimpleEvent(document, "visibilitychange")
                }

                // 4. Wake while already lost (with hidden pause preserving budget & missed-event detection).
                simulatedVisibility = "hidden"
                dispatchSimpleEvent(document, "visibilitychange")
                val hiddenExt = fixture.requireLoseContextExtension(gl)
                fixture.loseAndAwaitDispatch(gl, hiddenExt, "wake while lost") {
                    delay(500) // hidden time must NOT consume budget or fail
                    assertEquals(0, fixture.failureEvents.size, "Hidden loss failures: ${fixture.failureEvents}")
                    simulatedVisibility = "visible"
                    dispatchSimpleEvent(document, "visibilitychange")
                }
                checkRedraw("restore after hidden loss", attachesAtStart + 2) {
                    restoreWebGlContext(hiddenExt)
                }
                fixture.assertNoUncaughtErrors()
                assertEquals(0, fixture.failureEvents.size, "Visibility renderer failures: ${fixture.failureEvents}")
            } catch (failure: Throwable) {
                fixture.reportFailure("visibleAndPageShowRedraw visibility=$simulatedVisibility lifecycle=${observedLifecycle?.currentState}", failure)
            } finally {
                fixture.dispose()
                invokeCleanup(restoreVisibility)
            }
        }
    }

    @Test
    fun zeroBoxDefersAttachment() = runTest {
        withContext(Dispatchers.Default) {
            awaitSkikoReady()

            // Part A: Custom ComposeWindowState without initial value stays Detached, and 0x0 / single-axis-zero defer attachment.
            val manualState = ManualWindowState()
            val fixtureA = WebGlWindowFixture.create(widthPx = 220, heightPx = 150, customState = manualState) {
                MarkerQuadrants(accentColor = COLOR_ACCENT_0)
            }
            try {
                dispatchSimpleEvent(document, "visibilitychange")
                dispatchPageTransition(window, "pageshow", persisted = false)
                delay(120)
                assertEquals(WebGlSurfaceState.Detached, fixtureA.window.currentSurfaceState)
                assertEquals(0, fixtureA.window.attachAttemptCount)

                for (zeroBox in listOf(IntSize(0, 0), IntSize(220, 0), IntSize(0, 150))) {
                    manualState.emit(zeroBox)
                    delay(60)
                    assertEquals(WebGlSurfaceState.Detached, fixtureA.window.currentSurfaceState, "Zero box $zeroBox must stay Detached.")
                    assertEquals(0, fixtureA.window.attachAttemptCount, "Zero box $zeroBox must never attach.")
                }

                manualState.emit(IntSize(220, 150))
                val frame = fixtureA.awaitNextPixelFrame()
                assertEquals(WebGlSurfaceState.Ready, fixtureA.window.currentSurfaceState)
                assertEquals(1, fixtureA.window.attachAttemptCount)
                fixtureA.assertMarkerPixels(frame, 220, 150, COLOR_ACCENT_0)
                fixtureA.assertNoUncaughtErrors()
            } finally {
                fixtureA.dispose()
            }

            // Part B: DefaultWindowState starting hidden (0x0), restore while hidden, and #kodex-app[hidden]
            // 0x0 -> same positive size toggle WITHOUT visibilitychange or window resize must force redraw without rebuild.
            val fixtureB = WebGlWindowFixture.create(widthPx = 240, heightPx = 160, initiallyHidden = true) {
                MarkerQuadrants(accentColor = COLOR_ACCENT_0)
            }
            try {
                delay(120)
                assertEquals(WebGlSurfaceState.Detached, fixtureB.window.currentSurfaceState)
                assertEquals(0, fixtureB.window.attachAttemptCount)

                // Unhide container -> ResizeObserver delivers 240x160 -> first positive box attaches.
                fixtureB.container.hidden = false
                val firstFrame = fixtureB.awaitNextPixelFrame()
                assertEquals(1, fixtureB.window.attachAttemptCount)
                fixtureB.assertMarkerPixels(firstFrame, 240, 160, COLOR_ACCENT_0)
                val gl = fixtureB.requireWebGl2()
                val ext = fixtureB.requireLoseContextExtension(gl)

                // Lose context, hide container (0x0), restore while hidden -> must NOT attach until container becomes positive.
                loseWebGlContext(ext)
                awaitCondition(5_000) { fixtureB.window.currentSurfaceState == WebGlSurfaceState.ContextLost }
                fixtureB.container.hidden = true
                delay(80)
                restoreWebGlContext(ext)
                delay(200)
                assertEquals(1, fixtureB.window.attachAttemptCount, "Restore while container hidden/0x0 must defer attachTo.")

                fixtureB.container.hidden = false
                awaitCondition(5_000) {
                    fixtureB.window.attachAttemptCount == 2 &&
                        fixtureB.window.currentSurfaceState == WebGlSurfaceState.Ready &&
                        !fixtureB.window.hasActiveRecoveryCycle
                }
                fixtureB.assertMarkerPixels(requireNotNull(fixtureB.latestPixelFrame), 240, 160, COLOR_ACCENT_0)

                // Healthy #kodex-app[hidden] 0x0 -> exact same 240x160 (NO visibilitychange, NO window resize).
                val rendersBeforeHide = fixtureB.window.sceneRenderCount
                val attachesBeforeHide = fixtureB.window.attachAttemptCount
                fixtureB.container.hidden = true
                delay(100) // let ResizeObserver deliver 0x0 (E: true -> false sets dirty = true)
                fixtureB.container.hidden = false
                awaitCondition(5_000) {
                    fixtureB.window.sceneRenderCount > rendersBeforeHide
                }
                assertEquals(attachesBeforeHide, fixtureB.window.attachAttemptCount, "Same-size unhide must redraw without rebuild.")
                fixtureB.assertMarkerPixels(requireNotNull(fixtureB.latestPixelFrame), 240, 160, COLOR_ACCENT_0)
                fixtureB.assertNoUncaughtErrors()
                assertEquals(0, fixtureB.failureEvents.size)
            } finally {
                fixtureB.dispose()
            }
        }
    }

    @Test
    fun queuedFrameCannotRetargetScene() = runTest {
        withContext(Dispatchers.Default) {
            awaitSkikoReady()

            // Interleaving (1): Same-task needRender() -> loseContext(), F runs in ContextLost before restored.
            val accent1 = mutableStateOf(COLOR_ACCENT_0)
            val fixture1 = WebGlWindowFixture.create(widthPx = 220, heightPx = 150) {
                MarkerQuadrants(accentColor = accent1.value)
            }
            try {
                val initFrame = fixture1.awaitNextPixelFrame()
                fixture1.assertMarkerPixels(initFrame, 220, 150, COLOR_ACCENT_0)
                val gl = fixture1.requireWebGl2()
                val ext = fixture1.requireLoseContextExtension(gl)

                val rendersBefore = fixture1.window.sceneRenderCount
                var rafSeq1 = 0
                var fQueued1 = -1
                val rafRan1 = mutableListOf<Int>()
                val unspy1 = installRafSpy(
                    onSchedule = {
                        rafSeq1++
                        if (fQueued1 < 0) {
                            fQueued1 = rafSeq1
                            // Same-task loseContext immediately after Skiko queues F via rAF.
                            loseWebGlContext(ext)
                        }
                        rafSeq1
                    },
                    onInvokeStart = { id -> rafRan1 += id },
                )
                try {
                    accent1.value = COLOR_ACCENT_1
                    Snapshot.sendApplyNotifications()
                    awaitCondition(5_000) {
                        fQueued1 > 0 &&
                            fixture1.window.currentSurfaceState == WebGlSurfaceState.ContextLost &&
                            fQueued1 in rafRan1
                    }
                    awaitNextAnimationFrame()
                    assertEquals(rendersBefore, fixture1.window.sceneRenderCount, "Queued F in ContextLost must not call scene.render.")

                    restoreWebGlContext(ext)
                    awaitCondition(5_000) {
                        fixture1.window.currentSurfaceState == WebGlSurfaceState.Ready &&
                            !fixture1.window.hasActiveRecoveryCycle &&
                            fixture1.window.sceneRenderCount > rendersBefore
                    }
                    fixture1.assertMarkerPixels(requireNotNull(fixture1.latestPixelFrame), 220, 150, COLOR_ACCENT_1)
                    fixture1.assertNoUncaughtErrors()
                } finally {
                    invokeCleanup(unspy1)
                }
            } finally {
                fixture1.dispose()
            }

            // Interleaving (2): needRender() -> loseContext() -> restoreContext(); F executes AFTER restored and
            // BEFORE newly registered FIFO barrier rAF B (F queued < seal < B queued, no reuse of old confirm rAF).
            val accent2 = mutableStateOf(COLOR_ACCENT_0)
            val fixture2 = WebGlWindowFixture.create(widthPx = 220, heightPx = 150) {
                MarkerQuadrants(accentColor = accent2.value)
            }
            try {
                val initFrame = fixture2.awaitNextPixelFrame()
                fixture2.assertMarkerPixels(initFrame, 220, 150, COLOR_ACCENT_0)
                val gl = fixture2.requireWebGl2()
                val ext = fixture2.requireLoseContextExtension(gl)

                var rafSeq = 0
                var fQueuedAt = -1
                val rafRanEvents = mutableListOf<Int>()
                var sealRafMarker = -1
                var bAttachRafMarker = -1
                var rendersDuringRestoring = 0
                val lostListenerCleanup = addBubbleListener(fixture2.canvas, "webglcontextlost") { _ ->
                    if (sealRafMarker < 0) {
                        sealRafMarker = rafSeq
                        // Per WebGL spec, invoke restoreContext() after webglcontextlost dispatch completes.
                        scheduleZeroTimeout { restoreWebGlContext(ext) }
                    }
                }
                val unspyRaf = installRafSpy(
                    onSchedule = {
                        rafSeq++
                        if (fQueuedAt < 0) {
                            fQueuedAt = rafSeq
                            // Immediately trigger loss in the exact same task Skiko queued F.
                            loseWebGlContext(ext)
                        }
                        rafSeq
                    },
                    onInvokeStart = { id ->
                        rafRanEvents += id
                        if (fixture2.window.currentSurfaceState == WebGlSurfaceState.Restoring && bAttachRafMarker < 0 && sealRafMarker >= 0 && id > sealRafMarker) {
                            bAttachRafMarker = id
                        }
                    },
                )
                try {
                    val rendersBefore = fixture2.window.sceneRenderCount
                    val attachesBefore = fixture2.window.attachAttemptCount
                    accent2.value = COLOR_ACCENT_2
                    Snapshot.sendApplyNotifications()

                    awaitCondition(5_000) {
                        if (fixture2.window.currentSurfaceState == WebGlSurfaceState.Restoring) {
                            rendersDuringRestoring = fixture2.window.sceneRenderCount - rendersBefore
                        }
                        fQueuedAt > 0 &&
                            sealRafMarker >= fQueuedAt &&
                            fixture2.window.attachAttemptCount == attachesBefore + 1 &&
                            fixture2.window.currentSurfaceState == WebGlSurfaceState.Ready &&
                            !fixture2.window.hasActiveRecoveryCycle &&
                            fixture2.window.sceneRenderCount > rendersBefore
                    }
                    assertEquals(0, rendersDuringRestoring, "Old frame F must not call scene.render while Restoring.")
                    assertTrue(sealRafMarker >= fQueuedAt, "Seal ($sealRafMarker) must occur after F queued ($fQueuedAt).")
                    assertTrue(bAttachRafMarker > sealRafMarker, "Barrier B ($bAttachRafMarker) must be newly registered after seal ($sealRafMarker).")
                    val fRunIdx = rafRanEvents.indexOf(fQueuedAt)
                    val bRunIdx = rafRanEvents.indexOf(bAttachRafMarker)
                    assertTrue(fRunIdx in 0 until bRunIdx, "Same-window FIFO: F ($fQueuedAt at $fRunIdx) must execute before B ($bAttachRafMarker at $bRunIdx).")
                    fixture2.assertMarkerPixels(requireNotNull(fixture2.latestPixelFrame), 220, 150, COLOR_ACCENT_2)
                    fixture2.assertNoUncaughtErrors()
                } finally {
                    invokeCleanup(unspyRaf)
                    invokeCleanup(lostListenerCleanup)
                }
            } finally {
                fixture2.dispose()
            }

            // Interleaving (3): needRender() -> dispose(), queued F runs after dispose and must not call scene.render.
            val accent3 = mutableStateOf(COLOR_ACCENT_0)
            val fixture3 = WebGlWindowFixture.create(widthPx = 220, heightPx = 150) {
                MarkerQuadrants(accentColor = accent3.value)
            }
            try {
                fixture3.awaitNextPixelFrame()
                var rafSeq3 = 0
                var fQueued3 = -1
                var rendersAtDispose = -1
                val rafRan3 = mutableListOf<Int>()
                val unspy3 = installRafSpy(
                    onSchedule = {
                        rafSeq3++
                        if (fQueued3 < 0) {
                            fQueued3 = rafSeq3
                            rendersAtDispose = fixture3.window.sceneRenderCount
                            fixture3.window.dispose()
                        }
                        rafSeq3
                    },
                    onInvokeStart = { id -> rafRan3 += id },
                )
                try {
                    accent3.value = COLOR_ACCENT_3
                    Snapshot.sendApplyNotifications()
                    awaitCondition(5_000) { fQueued3 > 0 && fQueued3 in rafRan3 }
                    awaitNextAnimationFrame()
                    assertEquals(WebGlSurfaceState.Disposed, fixture3.window.currentSurfaceState)
                    assertEquals(rendersAtDispose, fixture3.window.sceneRenderCount, "Queued F after dispose must not enter scene.render.")
                    fixture3.assertNoUncaughtErrors()
                } finally {
                    invokeCleanup(unspy3)
                }
            } finally {
                fixture3.dispose()
            }

            // Interleaving (4a): Real synchronous JS TypeError inside attachTo is caught by Throwable boundary,
            // enters Unrecoverable once, and sizeFlow collector survives.
            val stateJsErr = ManualWindowState()
            val fixtureJsErr = WebGlWindowFixture.create(
                widthPx = 200,
                heightPx = 140,
                customState = stateJsErr,
                attachLayer = { _, _ -> throwSyncJsTypeError("injected-attach-js-typeerror") },
            ) {
                MarkerQuadrants(accentColor = COLOR_ACCENT_0)
            }
            try {
                stateJsErr.emit(IntSize(200, 140))
                awaitCondition(5_000) {
                    fixtureJsErr.window.currentSurfaceState == WebGlSurfaceState.Unrecoverable &&
                        fixtureJsErr.failureEvents.size == 1
                }
                assertEquals("attach-failed", fixtureJsErr.failureEvents.single().reason)
                // Collector must still consume subsequent emissions without throwing or firing a second event.
                stateJsErr.emit(IntSize(240, 160))
                awaitCondition(5_000) { stateJsErr.collectedCount >= 2 }
                delay(60)
                assertEquals(1, fixtureJsErr.failureEvents.size)
                fixtureJsErr.assertNoUncaughtErrors()
            } finally {
                fixtureJsErr.dispose()
            }

            // Interleaving (4b): Kotlin exception inside attachTo is caught, enters Unrecoverable once, collector survives.
            val stateKtErr = ManualWindowState()
            val fixtureKtErr = WebGlWindowFixture.create(
                widthPx = 200,
                heightPx = 140,
                customState = stateKtErr,
                attachLayer = { _, _ -> throw IllegalStateException("injected-kotlin-attach-failure") },
            ) {
                MarkerQuadrants(accentColor = COLOR_ACCENT_0)
            }
            try {
                stateKtErr.emit(IntSize(200, 140))
                awaitCondition(5_000) {
                    fixtureKtErr.window.currentSurfaceState == WebGlSurfaceState.Unrecoverable &&
                        fixtureKtErr.failureEvents.size == 1
                }
                assertEquals("attach-failed", fixtureKtErr.failureEvents.single().reason)
                stateKtErr.emit(IntSize(230, 150))
                awaitCondition(5_000) { stateKtErr.collectedCount >= 2 }
                delay(60)
                assertEquals(1, fixtureKtErr.failureEvents.size)
                fixtureKtErr.assertNoUncaughtErrors()
            } finally {
                fixtureKtErr.dispose()
            }

            // Interleaving (4c): CancellationException in attachTo MUST propagate (never swallowed into Unrecoverable).
            val stateCancel = ManualWindowState()
            val fixtureCancel = WebGlWindowFixture.create(
                widthPx = 200,
                heightPx = 140,
                customState = stateCancel,
                attachLayer = { _, _ -> throw CancellationException("injected-cancellation") },
            ) {
                MarkerQuadrants(accentColor = COLOR_ACCENT_0)
            }
            try {
                stateCancel.emit(IntSize(200, 140))
                delay(150)
                assertNotEquals(
                    WebGlSurfaceState.Unrecoverable,
                    fixtureCancel.window.currentSurfaceState,
                    "CancellationException must not transition window to Unrecoverable.",
                )
                assertEquals(0, fixtureCancel.failureEvents.size, "CancellationException must emit zero failure events.")
            } finally {
                fixtureCancel.dispose()
            }

            // Interleaving (4d): Initial mount with no WebGL2 GPU (getContext returns null) degrades with context-unavailable.
            val stateNoGpu = ManualWindowState()
            val fixtureNoGpu = WebGlWindowFixture.create(
                widthPx = 200,
                heightPx = 140,
                customState = stateNoGpu,
                beforeWindowInit = { canvas -> patchCanvasGetContextNull(canvas) },
                attachLayer = { _, _ -> },
            ) {
                MarkerQuadrants(accentColor = COLOR_ACCENT_0)
            }
            try {
                stateNoGpu.emit(IntSize(200, 140))
                awaitCondition(5_000) {
                    fixtureNoGpu.window.currentSurfaceState == WebGlSurfaceState.Unrecoverable &&
                        fixtureNoGpu.failureEvents.size == 1
                }
                assertEquals("context-unavailable", fixtureNoGpu.failureEvents.single().reason)
                fixtureNoGpu.assertNoUncaughtErrors()
            } finally {
                fixtureNoGpu.dispose()
            }
        }
    }
}

private val COLOR_BG = Color(0xFF102030)
private val COLOR_TL = Color(0xFFD02030)
private val COLOR_TR = Color(0xFF20B050)
private val COLOR_BL = Color(0xFF2860D8)
private val COLOR_BR = Color(0xFFE09820)

private val COLOR_ACCENT_0 = Color(0xFF8830C8)
private val COLOR_ACCENT_1 = Color(0xFF20C0D0)
private val COLOR_ACCENT_2 = Color(0xFFD84090)
private val COLOR_ACCENT_3 = Color(0xFF70C828)
private val COLOR_ACCENT_4 = Color(0xFFF06020)
private val COLOR_ACCENT_5 = Color(0xFF3890F0)

@Composable
private fun MarkerQuadrants(
    accentColor: Color,
    modifier: Modifier = Modifier,
) {
    Layout(
        content = {},
        modifier = modifier.drawBehind {
            val w = size.width
            val h = size.height
            drawRect(COLOR_BG, Offset.Zero, Size(w, h))
            drawRect(COLOR_TL, Offset(0f, 0f), Size(w / 2f, h / 2f))
            drawRect(COLOR_TR, Offset(w / 2f, 0f), Size(w / 2f, h / 2f))
            drawRect(COLOR_BL, Offset(0f, h / 2f), Size(w / 2f, h / 2f))
            drawRect(COLOR_BR, Offset(w / 2f, h / 2f), Size(w / 2f, h / 2f))
            drawRect(
                color = accentColor,
                topLeft = Offset(w * 0.35f, h * 0.35f),
                size = Size(w * 0.30f, h * 0.30f),
            )
        },
    ) { _, constraints ->
        layout(constraints.maxWidth, constraints.maxHeight) {}
    }
}

private class DragTargetTestNode(
    var onMovedPos: (Offset) -> Unit,
) : DelegatingNode() {
    init {
        delegate(
            DragAndDropTargetModifierNode(
                shouldStartDragAndDrop = { true },
                target = object : DragAndDropTarget {
                    override fun onMoved(event: DragAndDropEvent) {
                        onMovedPos(event.offset)
                    }

                    override fun onDrop(event: DragAndDropEvent): Boolean {
                        onMovedPos(event.offset)
                        return true
                    }
                },
            ),
        )
    }
}

private data class DragTargetTestElement(
    val onMovedPos: (Offset) -> Unit,
) : ModifierNodeElement<DragTargetTestNode>() {
    override fun create(): DragTargetTestNode = DragTargetTestNode(onMovedPos)
    override fun update(node: DragTargetTestNode) {
        node.onMovedPos = onMovedPos
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "dragTargetTest"
    }
}

private data class RgbaPixel(val r: Int, val g: Int, val b: Int, val a: Int)

private data class CapturedFramePixels(
    val generation: Long,
    val renderSeq: Long,
    val width: Int,
    val height: Int,
    val tl: RgbaPixel,
    val tr: RgbaPixel,
    val bl: RgbaPixel,
    val br: RgbaPixel,
    val center: RgbaPixel,
)

private data class FailureEventRecord(
    val generation: Long,
    val reason: String,
    val canvasInComposedPath: Boolean,
)

private class ManualWindowState : ComposeWindowState {
    private class Batch(val sizes: List<IntSize>, val afterCollect: () -> Unit)
    private val channel = Channel<Batch>(Channel.UNLIMITED)
    override val globalEvents = EventTargetListener(window)
    val collectedSizes = mutableListOf<IntSize>()
    val collectedCount: Int get() = collectedSizes.size

    fun emit(size: IntSize) = emitBatch(listOf(size)) {}

    fun emitBatch(sizes: List<IntSize>, afterCollect: () -> Unit) {
        channel.trySend(Batch(sizes, afterCollect)).getOrThrow()
    }

    override fun sizeFlow(): Flow<IntSize> = kotlinx.coroutines.flow.flow {
        channel.receiveAsFlow().collect { batch ->
            for (size in batch.sizes) {
                emit(size)
                collectedSizes += size
            }
            batch.afterCollect()
        }
    }
}

private class WebGlWindowFixture private constructor(
    val container: HTMLDivElement,
    val canvas: HTMLCanvasElement,
    val window: ComposeWindow,
    private val errorCleanup: JsAny,
    private val failureCleanup: JsAny,
) {
    val uncaughtErrors = mutableListOf<String>()
    val failureEvents = mutableListOf<FailureEventRecord>()
    var latestPixelFrame: CapturedFramePixels? = null
        private set
    var extraFrameHook: ((Long, Long) -> Unit)? = null
    private var disposed = false

    fun setContainerCssSize(widthPx: Int, heightPx: Int) {
        container.style.width = "${widthPx}px"
        container.style.height = "${heightPx}px"
    }

    fun requireWebGl2(): JsAny {
        val ctx = window.cachedWebGlContext ?: canvasGetWebGl2(canvas)
        assertNotNull(ctx, "Expected real WebGL2 context under SwiftShader Chrome launcher.")
        return ctx
    }

    fun requireLoseContextExtension(gl: JsAny): JsAny {
        val ext = glGetLoseContextExtension(gl)
        assertNotNull(ext, "Expected WEBGL_lose_context extension to be available.")
        return ext
    }

    suspend fun loseAndAwaitDispatch(gl: JsAny, ext: JsAny, stage: String, afterLoss: suspend () -> Unit = {}) {
        var lost: Event? = null
        val cleanup = addBubbleListener(canvas, "webglcontextlost") { event -> lost = event }
        try {
            loseWebGlContext(ext)
            afterLoss()
            // Polling can detect a loss before Chrome dispatches the event. currentTarget
            // is cleared when dispatch ends; only then is restoreContext() permitted.
            awaitCondition(5_000, { "$stage: lost=${lost != null}, prevented=${lost?.defaultPrevented}, glLost=${glIsContextLost(gl)}" }) {
                lost != null && lost.currentTarget == null && glIsContextLost(gl) &&
                    window.currentSurfaceState == WebGlSurfaceState.ContextLost && window.hasActiveRecoveryCycle
            }
            assertTrue(lost?.defaultPrevented == true, "$stage: webglcontextlost was not defaultPrevented")
        } finally {
            invokeCleanup(cleanup)
        }
    }

    suspend fun awaitNextPixelFrame(
        timeoutMs: Long = 10_000,
        prevSeq: Long = latestPixelFrame?.renderSeq ?: -1L,
        stage: String = "initial frame",
        accept: (CapturedFramePixels) -> Boolean = { true },
    ): CapturedFramePixels {
        awaitCondition(timeoutMs, { "$stage: expected current generation and renderSeq > $prevSeq" }) {
            val f = latestPixelFrame
            f != null && f.generation == window.currentSurfaceGeneration && f.renderSeq > prevSeq && accept(f)
        }
        return requireNotNull(latestPixelFrame)
    }

    fun reportFailure(stage: String, failure: Throwable): Nothing {
        // Karma can surface Wasm assertion failures as just "AssertionError".
        println(
            "$stage: ${failure.message}; state=${window.currentSurfaceState}, generation=${window.currentSurfaceGeneration}, " +
                "active=${window.hasActiveRecoveryCycle}, renders=${window.sceneRenderCount}, attaches=${window.attachAttemptCount}, " +
                "last=$latestPixelFrame, failures=$failureEvents, errors=$uncaughtErrors",
        )
        throw failure
    }

    fun assertMarkerPixels(
        frame: CapturedFramePixels,
        expectedW: Int,
        expectedH: Int,
        expectedAccent: Color,
    ) {
        assertEquals(expectedW, frame.width, "drawingBufferWidth mismatch")
        assertEquals(expectedH, frame.height, "drawingBufferHeight mismatch")
        assertRgbNear(frame.tl, COLOR_TL, "top-left quadrant")
        assertRgbNear(frame.tr, COLOR_TR, "top-right quadrant")
        assertRgbNear(frame.bl, COLOR_BL, "bottom-left quadrant")
        assertRgbNear(frame.br, COLOR_BR, "bottom-right quadrant")
        assertRgbNear(frame.center, expectedAccent, "center accent")
    }

    fun assertNoUncaughtErrors() {
        assertEquals(emptyList(), uncaughtErrors, "Unexpected uncaught window/promise errors: $uncaughtErrors")
    }

    fun dispose() {
        if (disposed) return
        disposed = true
        extraFrameHook = null
        window.onFrameFlushedMicrotask = null
        window.dispose()
        invokeCleanup(failureCleanup)
        invokeCleanup(errorCleanup)
        container.remove()
    }

    companion object {
        fun create(
            widthPx: Int,
            heightPx: Int,
            initiallyHidden: Boolean = false,
            customState: ComposeWindowState? = null,
            beforeWindowInit: ((HTMLCanvasElement) -> Unit)? = null,
            attachLayer: (SkiaLayer, HTMLCanvasElement) -> Unit = { layer, target -> layer.attachTo(target) },
            content: @Composable () -> Unit,
        ): WebGlWindowFixture {
            val container = (document.createElement("div") as HTMLDivElement).apply {
                style.position = "fixed"
                style.left = "0px"
                style.top = "0px"
                style.width = "${widthPx}px"
                style.height = "${heightPx}px"
                style.margin = "0px"
                style.padding = "0px"
                style.setProperty("overflow", "hidden")
                hidden = initiallyHidden
            }
            document.body!!.appendChild(container)

            val positioning = (document.createElement("div") as HTMLDivElement).apply {
                style.position = "relative"
            }
            container.appendChild(positioning)

            val shadowHost = (document.createElement("div") as HTMLDivElement).apply {
                style.position = "relative"
            }
            positioning.appendChild(shadowHost)

            val shadowRoot = shadowHost.attachShadow(ShadowRootInit(ShadowRootMode.OPEN))
            val appContainer = (document.createElement("div") as HTMLElement).apply {
                style.position = "relative"
            }
            shadowRoot.appendChild(appContainer)

            val canvas = document.createElement("canvas") as HTMLCanvasElement
            appContainer.appendChild(canvas)

            val interopContainer = (document.createElement("div") as HTMLDivElement).apply {
                style.position = "absolute"
                style.top = "0px"
                style.left = "0px"
            }
            positioning.appendChild(interopContainer)

            beforeWindowInit?.invoke(canvas)

            lateinit var bound: WebGlWindowFixture
            val boundErrCleanup = installGlobalErrorCapture { msg -> bound.uncaughtErrors += msg }
            val boundFailCleanup = installRendererFailedListener(container, canvas) { gen, reason, inPath ->
                bound.failureEvents += FailureEventRecord(gen.toLong(), reason, inPath)
            }

            val winState = customState ?: DefaultWindowState(container)
            val composeWindow = ComposeWindow(
                canvas = canvas,
                rootNode = shadowRoot,
                layerRoot = appContainer,
                interopContainerElement = interopContainer,
                a11yContainerElement = null,
                configuration = ComposeViewportConfiguration().apply { isA11YEnabled = false },
                content = content,
                state = winState,
                attachLayer = attachLayer,
            )

            bound = WebGlWindowFixture(
                container = container,
                canvas = canvas,
                window = composeWindow,
                errorCleanup = boundErrCleanup,
                failureCleanup = boundFailCleanup,
            )
            composeWindow.onFrameFlushedMicrotask = { gen, seq ->
                val gl = composeWindow.cachedWebGlContext
                if (gl != null && !glIsContextLost(gl)) {
                    val w = glDrawingBufferWidth(gl)
                    val h = glDrawingBufferHeight(gl)
                    if (w > 4 && h > 4) {
                        bound.latestPixelFrame = CapturedFramePixels(
                            generation = gen,
                            renderSeq = seq,
                            width = w,
                            height = h,
                            tl = readTopDownPixel(gl, w, h, w / 5, h / 5),
                            tr = readTopDownPixel(gl, w, h, (w * 4) / 5, h / 5),
                            bl = readTopDownPixel(gl, w, h, w / 5, (h * 4) / 5),
                            br = readTopDownPixel(gl, w, h, (w * 4) / 5, (h * 4) / 5),
                            center = readTopDownPixel(gl, w, h, w / 2, h / 2),
                        )
                    }
                }
                bound.extraFrameHook?.invoke(gen, seq)
            }
            return bound
        }
    }
}

private fun readTopDownPixel(gl: JsAny, width: Int, height: Int, x: Int, topY: Int): RgbaPixel {
    val glX = x.coerceIn(0, width - 1)
    val glY = (height - 1 - topY).coerceIn(0, height - 1)
    val packed = glReadPixelPacked(gl, glX, glY)
    return RgbaPixel(
        r = (packed ushr 24) and 0xFF,
        g = (packed ushr 16) and 0xFF,
        b = (packed ushr 8) and 0xFF,
        a = packed and 0xFF,
    )
}

private fun rgbNear(pixel: RgbaPixel, color: Color, tolerance: Int = 6): Boolean {
    val er = (color.red * 255f + 0.5f).toInt()
    val eg = (color.green * 255f + 0.5f).toInt()
    val eb = (color.blue * 255f + 0.5f).toInt()
    return abs(pixel.r - er) <= tolerance &&
        abs(pixel.g - eg) <= tolerance &&
        abs(pixel.b - eb) <= tolerance &&
        pixel.a >= 245
}

private fun assertRgbNear(pixel: RgbaPixel, color: Color, label: String, tolerance: Int = 6) {
    val er = (color.red * 255f + 0.5f).toInt()
    val eg = (color.green * 255f + 0.5f).toInt()
    val eb = (color.blue * 255f + 0.5f).toInt()
    assertTrue(
        rgbNear(pixel, color, tolerance),
        "$label pixel mismatch: expected rgb($er,$eg,$eb) +/-$tolerance, got $pixel",
    )
}

private fun assertNearFloat(expected: Float, actual: Float, tolerance: Float, label: String) {
    assertTrue(
        abs(expected - actual) <= tolerance,
        "$label: expected $expected +/-$tolerance, got $actual",
    )
}

private suspend fun awaitSkikoReady() {
    val ready = CompletableDeferred<Unit>()
    onWasmReady { ready.complete(Unit) }
    withTimeout(15_000) { ready.await() }
}

private suspend fun awaitCondition(timeoutMs: Long, diagnostic: (() -> String)? = null, predicate: () -> Boolean) {
    try {
        withTimeout(timeoutMs) {
            while (!predicate()) {
                delay(16)
            }
        }
    } catch (failure: kotlinx.coroutines.TimeoutCancellationException) {
        if (diagnostic != null) println("Timed out after ${timeoutMs}ms: ${diagnostic()}")
        throw failure
    }
}

private suspend fun awaitNextAnimationFrame() {
    val deferred = CompletableDeferred<Unit>()
    requestOneAnimationFrame { deferred.complete(Unit) }
    withTimeout(5_000) { deferred.await() }
}

private fun requestOneAnimationFrame(callback: () -> Unit): Unit = js("window.requestAnimationFrame(() => callback())")

private fun scheduleZeroTimeout(callback: () -> Unit): Unit = js("window.setTimeout(() => callback(), 0)")

private fun perfNowMs(): Double = js("performance.now()")

private fun invokeCleanup(cleanup: JsAny): Unit = js("cleanup()")

private fun canvasGetWebGl2(canvas: HTMLCanvasElement): JsAny? = js("canvas.getContext('webgl2')")

private fun glIsContextLost(gl: JsAny): Boolean = js("Boolean(gl.isContextLost())")

private fun glGetError(gl: JsAny): Int = js("gl.getError() | 0")

private fun glDrawingBufferWidth(gl: JsAny): Int = js("gl.drawingBufferWidth | 0")

private fun glDrawingBufferHeight(gl: JsAny): Int = js("gl.drawingBufferHeight | 0")

private fun glGetLoseContextExtension(gl: JsAny): JsAny? = js("gl.getExtension('WEBGL_lose_context')")

private fun loseWebGlContext(ext: JsAny): Unit = js("ext.loseContext()")

private fun restoreWebGlContext(ext: JsAny): Unit = js("ext.restoreContext()")

private fun glReadPixelPacked(gl: JsAny, x: Int, y: Int): Int = js(
    """(() => {
        const buf = new Uint8Array(4);
        gl.readPixels(x, y, 1, 1, gl.RGBA, gl.UNSIGNED_BYTE, buf);
        return ((buf[0] << 24) | (buf[1] << 16) | (buf[2] << 8) | buf[3]) | 0;
    })()""",
)

private fun readUsedJsHeapBytes(): Double = js(
    "(performance && performance.memory && typeof performance.memory.usedJSHeapSize === 'number') ? performance.memory.usedJSHeapSize : -1",
)

private fun addBubbleListener(target: JsAny, type: String, onEvent: (Event) -> Unit): JsAny = js(
    """(() => {
        const fn = (e) => onEvent(e);
        target.addEventListener(type, fn, false);
        return () => target.removeEventListener(type, fn, false);
    })()""",
)

private fun dispatchSimpleEvent(target: JsAny, type: String): Unit = js("target.dispatchEvent(new Event(type))")

private fun dispatchCancelableEvent(target: JsAny, type: String): Unit = js(
    "target.dispatchEvent(new Event(type, { cancelable: true }))",
)

private fun dispatchPageTransition(target: JsAny, type: String, persisted: Boolean): Unit = js(
    "target.dispatchEvent(new PageTransitionEvent(type, { persisted: persisted }))",
)

private fun dispatchMousePointer(
    canvas: HTMLCanvasElement,
    type: String,
    offsetX: Double,
    offsetY: Double,
    buttons: Int,
): Unit = js(
    """(() => {
        const rect = canvas.getBoundingClientRect();
        const evt = new PointerEvent(type, {
            bubbles: true,
            cancelable: true,
            pointerId: 1,
            pointerType: 'mouse',
            clientX: rect.left + offsetX,
            clientY: rect.top + offsetY,
            button: 0,
            buttons: buttons,
        });
        canvas.dispatchEvent(evt);
    })()""",
)

private fun dispatchTouchPointer(
    canvas: HTMLCanvasElement,
    type: String,
    pointerId: Int,
    clientX: Double,
    clientY: Double,
): Unit = js(
    """(() => {
        const evt = new PointerEvent(type, {
            bubbles: true,
            cancelable: true,
            pointerId: pointerId,
            pointerType: 'touch',
            clientX: clientX,
            clientY: clientY,
            pressure: 0.5,
        });
        canvas.dispatchEvent(evt);
    })()""",
)

private fun dispatchDragEvent(
    canvas: HTMLCanvasElement,
    type: String,
    offsetX: Double,
    offsetY: Double,
): Unit = js(
    """(() => {
        const rect = canvas.getBoundingClientRect();
        const dt = typeof DataTransfer === 'function' ? new DataTransfer() : null;
        const evt = new DragEvent(type, {
            bubbles: true,
            cancelable: true,
            clientX: rect.left + offsetX,
            clientY: rect.top + offsetY,
            dataTransfer: dt,
        });
        canvas.dispatchEvent(evt);
    })()""",
)

private fun overrideDevicePixelRatio(provider: () -> Double): JsAny = js(
    """(() => {
        const orig = Object.getOwnPropertyDescriptor(window, 'devicePixelRatio');
        Object.defineProperty(window, 'devicePixelRatio', {
            configurable: true,
            get: () => provider(),
        });
        return () => {
            if (orig) Object.defineProperty(window, 'devicePixelRatio', orig);
            else delete window.devicePixelRatio;
        };
    })()""",
)

private fun overrideDocumentVisibilityState(provider: () -> String): JsAny = js(
    """(() => {
        const orig = Object.getOwnPropertyDescriptor(document, 'visibilityState');
        Object.defineProperty(document, 'visibilityState', {
            configurable: true,
            get: () => provider(),
        });
        return () => {
            if (orig) Object.defineProperty(document, 'visibilityState', orig);
            else delete document.visibilityState;
        };
    })()""",
)

private fun overrideIsContextLost(gl: JsAny, provider: () -> Boolean): JsAny = js(
    """(() => {
        const hadOwn = Object.prototype.hasOwnProperty.call(gl, 'isContextLost');
        const origDesc = Object.getOwnPropertyDescriptor(gl, 'isContextLost');
        gl.isContextLost = () => Boolean(provider());
        return () => {
            if (hadOwn && origDesc) Object.defineProperty(gl, 'isContextLost', origDesc);
            else delete gl.isContextLost;
        };
    })()""",
)

private fun installGlobalErrorCapture(onError: (String) -> Unit): JsAny = js(
    """(() => {
        const onErr = (e) => onError('error:' + String(e && (e.message || e.error || e)));
        const onRej = (e) => onError('rejection:' + String(e && e.reason));
        window.addEventListener('error', onErr);
        window.addEventListener('unhandledrejection', onRej);
        return () => {
            window.removeEventListener('error', onErr);
            window.removeEventListener('unhandledrejection', onRej);
        };
    })()""",
)

private fun installRendererFailedListener(
    container: HTMLElement,
    expectedCanvas: HTMLCanvasElement,
    onFailure: (Double, String, Boolean) -> Unit,
): JsAny = js(
    """(() => {
        const fn = (e) => {
            const detail = (e && e.detail) || {};
            const path = typeof e.composedPath === 'function' ? e.composedPath() : [];
            const inPath = path.indexOf(expectedCanvas) >= 0;
            onFailure(Number(detail.generation || 0), String(detail.reason || ''), inPath);
        };
        container.addEventListener('compose-web-renderer-failed', fn);
        return () => container.removeEventListener('compose-web-renderer-failed', fn);
    })()""",
)

private fun installRafSpy(
    onSchedule: () -> Int,
    onInvokeStart: (Int) -> Unit,
): JsAny = js(
    """(() => {
        const origRaf = window.requestAnimationFrame.bind(window);
        window.requestAnimationFrame = (cb) => {
            const seq = onSchedule();
            return origRaf((ts) => {
                onInvokeStart(seq);
                return cb(ts);
            });
        };
        return () => {
            window.requestAnimationFrame = origRaf;
        };
    })()""",
)

private fun throwSyncJsTypeError(message: String): Unit = js(
    """(() => { throw new TypeError(message); })()""",
)

private fun patchCanvasGetContextNull(canvas: HTMLCanvasElement): Unit = js(
    "{ canvas.getContext = () => null; }",
)
