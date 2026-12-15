@file:OptIn(
    androidx.compose.ui.ExperimentalComposeUiApi::class,
    kotlin.js.ExperimentalWasmJsInterop::class,
)

package androidx.compose.ui.window

import androidx.compose.ui.events.EventTargetListener
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.platform.BackingDomInput
import androidx.compose.ui.platform.ComposeCommandCommunicator
import androidx.compose.ui.text.input.EditCommand
import androidx.compose.ui.text.input.ImeOptions
import androidx.compose.ui.unit.IntSize
import kotlin.js.js
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.browser.document
import kotlinx.browser.window
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.w3c.dom.HTMLCanvasElement
import org.w3c.dom.HTMLDivElement
import org.w3c.dom.HTMLElement
import org.w3c.dom.HTMLTextAreaElement
import org.w3c.dom.OPEN
import org.w3c.dom.ShadowRootInit
import org.w3c.dom.ShadowRootMode
import org.w3c.dom.events.Event

class WebFocusHygieneTest {
    @Test
    fun clipTargetReturnsCanvasOnlyWhenStillFocused() = focusProbe {
        for ((key, type) in listOf("c" to "copy", "x" to "cut", "v" to "paste")) {
            val target = beginClip(key)
            target.dispatchEvent(Event(type))
            assertTrue(target.isConnected, "Clipboard dispatch must finish before removal")
            nextFrame()
            assertFalse(target.isConnected)
            assertFocused(canvas)
        }
        val pending = beginClip("c")
        pending.dispatchEvent(Event("copy"))
        composeWindow.dispose()
        assertFalse(pending.isConnected)
        externalEditor.focus()
        nextFrame()
        assertFocused(externalEditor)
    }

    @Test
    fun clipTargetFallbackCleansUpWithoutClipboardEvent() = focusProbe {
        val target = beginClip("v")
        withTimeout(3_000) {
            while (target.isConnected) delay(10)
        }
        assertFocused(canvas)
    }

    @Test
    fun clipTargetDoesNotStealFocusMovedToExternalTextarea() = focusProbe {
        val target = beginClip("x")
        target.dispatchEvent(Event("cut"))
        externalEditor.focus()
        assertFocused(externalEditor)
        nextFrame()
        assertFalse(target.isConnected)
        assertFocused(externalEditor)
    }

    @Test
    fun backingDomInputDisposeReturnsFocusToCanvasAndIsIdempotent() = focusProbe {
        withInput { input ->
            input.dispose()
            assertFalse(input.backingElement.isConnected)
            assertFocused(canvas)
            externalEditor.focus()
            input.dispose()
            nextFrame()
            assertFocused(externalEditor)
        }
    }

    @Test
    fun backingDomInputFocusRafCancelledOnDisposeOrBlur() = focusProbe {
        withInput { input ->
            val element = input.backingElement
            canvas.focus()
            nextFrame()
            assertFocused(element) // The iOS retry still works for this window's canvas.
            input.focus()
            externalEditor.focus()
            nextFrame()
            assertFocused(externalEditor)
            input.focus()
            input.blur()
            canvas.focus()
            nextFrame()
            assertFocused(canvas)
            input.focus()
            input.dispose()
            // A detached element ignores focus(), masking a stale callback. Reconnect it.
            layer.appendChild(element)
            nextFrame()
            assertFocused(canvas)
        }
    }
}

private fun focusProbe(block: suspend FocusWindow.() -> Unit) = runTest {
    withContext(Dispatchers.Default) {
        val ready = CompletableDeferred<Unit>()
        onSkikoReady { ready.complete(Unit) }
        withTimeout(15_000) { ready.await() }
        val host = document.createElement("div") as HTMLDivElement
        document.body!!.appendChild(host)
        try {
            val fixture = FocusWindow(host)
            try {
                fixture.canvas.focus()
                assertFocused(fixture.canvas)
                assertTrue(document.hasFocus(), "Canvas return requires a focused browser document")
                fixture.block()
            } finally {
                fixture.composeWindow.dispose()
            }
        } finally {
            host.remove()
        }
    }
}

private class FocusWindow(host: HTMLDivElement) {
    private val shadowHost = document.createElement("div") as HTMLDivElement
    private val shadow = shadowHost.attachShadow(ShadowRootInit(ShadowRootMode.OPEN))
    val layer = document.createElement("div") as HTMLDivElement
    val canvas = document.createElement("canvas") as HTMLCanvasElement
    private val interop = document.createElement("div") as HTMLDivElement
    val externalEditor = document.createElement("textarea") as HTMLTextAreaElement

    init {
        host.appendChild(shadowHost)
        shadow.appendChild(layer)
        layer.appendChild(canvas)
        host.appendChild(interop)
        interop.appendChild(externalEditor)
    }

    val composeWindow = ComposeWindow(
        canvas = canvas,
        rootNode = shadow,
        layerRoot = layer,
        interopContainerElement = interop,
        a11yContainerElement = null,
        configuration = ComposeViewportConfiguration().apply { isA11YEnabled = false },
        content = {},
        state = object : ComposeWindowState {
            override val globalEvents = EventTargetListener(window)
            override fun sizeFlow() = emptyFlow<IntSize>()
        },
    )

    fun beginClip(key: String): HTMLTextAreaElement {
        assertFocused(canvas)
        dispatchShortcut(canvas, key)
        val target = layer.querySelector("textarea") as HTMLTextAreaElement
        assertFocused(target)
        return target
    }

    suspend fun withInput(block: suspend (BackingDomInput) -> Unit) {
        val input = BackingDomInput(layer, ImeOptions.Default, object : ComposeCommandCommunicator {
            override fun sendEditCommand(commands: List<EditCommand>) = Unit
            override fun sendKeyboardEvent(keyboardEvent: KeyEvent) = false
            override fun currentTextLayoutResult() = null
        })
        try {
            input.register()
            input.focus()
            assertFocused(input.backingElement)
            block(input)
        } finally {
            input.dispose()
        }
    }
}

private fun dispatchShortcut(canvas: HTMLCanvasElement, key: String): Unit = js(
    """canvas.dispatchEvent(new KeyboardEvent("keydown", {
        key, code: "Key" + key.toUpperCase(), ctrlKey: true, metaKey: true,
        bubbles: true, cancelable: true
    }))"""
)

private fun assertFocused(element: HTMLElement) {
    assertTrue(hasDomFocus(element), "Expected focused ${element.tagName}")
}

private fun hasDomFocus(element: HTMLElement): Boolean =
    js("element.isConnected && element.getRootNode().activeElement === element")

private suspend fun nextFrame() {
    val frame = CompletableDeferred<Unit>()
    val id = window.requestAnimationFrame { frame.complete(Unit) }
    try {
        withTimeout(5_000) { frame.await() }
    } finally {
        window.cancelAnimationFrame(id)
    }
}
