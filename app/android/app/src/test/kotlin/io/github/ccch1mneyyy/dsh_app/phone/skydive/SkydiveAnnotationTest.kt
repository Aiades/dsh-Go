package io.github.ccch1mneyyy.dsh_app.phone.skydive

import org.junit.Assert.*
import org.junit.Test

class SkydiveAnnotationTest {
    @Test fun drawingColorParserMatchesPaletteAndHexFormats() {
        assertEquals(0xFFEF4444.toInt(), SkydiveAnnotationStore.parseDrawingColor(" RED "))
        assertEquals(0xFF22C55E.toInt(), SkydiveAnnotationStore.parseDrawingColor("green"))
        assertEquals(0x00000000, SkydiveAnnotationStore.parseDrawingColor("transparent"))
        assertEquals(0xFFAABBCC.toInt(), SkydiveAnnotationStore.parseDrawingColor("#abc"))
        assertEquals(0x44112233, SkydiveAnnotationStore.parseDrawingColor("#1234"))
        assertEquals(0xFF112233.toInt(), SkydiveAnnotationStore.parseDrawingColor("#112233"))
        assertEquals(0x44112233, SkydiveAnnotationStore.parseDrawingColor("#11223344"))
        assertEquals(SkydiveAnnotationStore.DEFAULT_COLOR_ARGB, SkydiveAnnotationStore.parseDrawingColor("bogus"))
    }

    @Test fun ringBufferCapsAt128AndSupportsEraserAndStreamingPreviews() {
        val store = SkydiveAnnotationStore()
        for (i in 1..140) {
            val res = store.applyCommand(
                commandId = "c_$i",
                cmd = SkydiveCommand.DrawLabel(id = null, at = SkydivePoint(0.2, 0.3), text = "item-$i"),
                wireW = 480,
                wireH = 1056,
            )
            assertTrue(res is SkydiveAnnotationStore.ApplyResult.Ok)
        }
        assertEquals(128, store.count())
        val (items, _) = store.snapshot()
        assertEquals("item-13", (items.first() as SkydiveAnnotationStore.DrawableItem.Label).text)
        assertEquals("item-140", (items.last() as SkydiveAnnotationStore.DrawableItem.Label).text)

        store.clearAll()
        assertEquals(0, store.count())

        // Draw an ink stroke and erase it with eraser gesture.
        val penRes = store.applyCommand(
            commandId = "ink_1",
            cmd = SkydiveCommand.DrawInk(
                id = "s1",
                tool = "pen",
                gesture = "stroke",
                color = "orange",
                size = 5.0,
                points = listOf(SkydivePoint(100.0, 200.0), SkydivePoint(150.0, 220.0)),
                text = null,
            ),
            wireW = 480,
            wireH = 1056,
        )
        assertEquals(SkydiveAnnotationStore.ApplyResult.Ok(1, changed = true), penRes)

        // Non-drawing ink lift gesture is a no-op.
        val liftRes = store.applyCommand(
            commandId = "ink_lift",
            cmd = SkydiveCommand.DrawInk(
                id = null,
                tool = "pen",
                gesture = "lift",
                color = null,
                size = null,
                points = emptyList(),
                text = null,
            ),
            wireW = 480,
            wireH = 1056,
        )
        assertEquals(SkydiveAnnotationStore.ApplyResult.Ok(1, changed = false), liftRes)

        // Eraser sweeps through (105, 205) and removes the stroke.
        val eraseRes = store.applyCommand(
            commandId = "ink_erase",
            cmd = SkydiveCommand.DrawInk(
                id = null,
                tool = "eraser",
                gesture = "stroke",
                color = null,
                size = 24.0,
                points = listOf(SkydivePoint(105.0, 205.0)),
                text = null,
            ),
            wireW = 480,
            wireH = 1056,
        )
        assertEquals(SkydiveAnnotationStore.ApplyResult.Ok(0, changed = true), eraseRes)

        // Streaming preview updates in place and clears when finalized or cancelled.
        store.setPreviewLabel("pv_1", "正在")
        store.setPreviewLabel("pv_1", "正在定位按钮")
        assertEquals(1, store.snapshot().second.size)
        assertEquals("正在定位按钮", store.snapshot().second.single().text)
        assertTrue(store.removePreviewLabel("pv_1"))
        assertTrue(store.snapshot().second.isEmpty())
    }

    @Test fun coordinateMappingHandlesNormalizedAndWirePixelSpaces() {
        val (nx, ny) = SkydiveAnnotationStore.mapToView(
            pt = SkydivePoint(0.5, 0.25),
            normalized = true,
            wireW = 480,
            wireH = 1056,
            viewW = 1260f,
            viewH = 2800f,
        )
        assertEquals(630f, nx, 0.01f)
        assertEquals(700f, ny, 0.01f)

        val (px, py) = SkydiveAnnotationStore.mapToView(
            pt = SkydivePoint(240.0, 528.0),
            normalized = false,
            wireW = 480,
            wireH = 1056,
            viewW = 1260f,
            viewH = 2800f,
        )
        assertEquals(630f, px, 0.01f)
        assertEquals(1400f, py, 0.01f)
    }
}
