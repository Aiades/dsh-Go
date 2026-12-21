package io.github.ccch1mneyyy.dsh_app.phone.skydive

import org.junit.Assert.*
import org.junit.Test

class SkydiveAnnotationTest {
    @Test fun labelsStayInTheVisibleAreaAndLeaveRoomForTheTarget() {
        val area = SkydiveLabelArea(24f, 54f, 316f, 520f)
        assertEquals(24f to 76f, area.place(2f, 54f, 120f, 40f, 22f))
        assertEquals(196f to 458f, area.place(320f, 520f, 120f, 40f, 22f))
        assertEquals(110f to 238f, area.place(170f, 300f, 120f, 40f, 22f))
        assertEquals(24f to 220f, area.place(170f, 500f, 292f, 258f, 22f))
    }

    @Test fun singleCaptionKeepsBottomGapUnlessTheKeyboardLeavesTooLittleSpace() {
        val area = SkydiveLabelArea(36f, 18f, 664f, 150f)
        assertEquals(134.16f, area.previewBottom(84f, 1f), .01f)
        assertEquals(150f, area.previewBottom(area.height, 1f), 0f)
    }

    @Test fun unchangedPreviewNeedsNoRedrawAndMostRecentUpdateGetsPriority() {
        val store = SkydiveAnnotationStore()
        assertFalse(store.setPreviewLabel("none", "  "))
        assertTrue(store.setPreviewLabel("a", "正在"))
        assertFalse(store.setPreviewLabel("a", "正在 "))
        assertTrue(store.setPreviewLabel("b", "第二条"))
        assertFalse(store.removePreviewLabel("a"))
        assertEquals("b", store.snapshot().second?.commandId)
        assertTrue(store.setPreviewLabel("a", "正在定位"))
        assertEquals("a", store.snapshot().second?.commandId)
        store.applyCommand(
            "a", SkydiveCommand.DrawLabel(null, SkydivePoint(0.5, 0.5), "已定位"), 480, 1056,
        )
        assertNull(store.snapshot().second)
        assertEquals(1, store.count())
    }

    @Test fun finalCaptionContinuesLiveEntryAndExpiresWithoutResurrectingEarlierText() {
        var now = 100L
        val store = SkydiveAnnotationStore { now }
        store.setPreviewLabel("old", "旧")
        now += 10L
        store.setPreviewLabel("new", "请")
        val started = now
        now += 50L
        store.setPreviewLabel("new", "请看")
        now += 100L
        store.applyCommand(
            "new", SkydiveCommand.DrawLabel(null, SkydivePoint(40.0, 40.0), "请看这里", positioned = false),
            480, 1056,
        )
        val caption = store.snapshot().second!!
        assertEquals(started, caption.start)
        assertEquals("请看这里", caption.text)
        assertEquals(0, store.count())
        store.expire(now + 1_000L)
        assertSame(caption, store.snapshot().second)
        store.expire(caption.end)
        assertNull(store.snapshot().second)
        store.setPreviewLabel("orphan", "未完成")
        store.expire(now + 8_000L)
        assertNull(store.snapshot().second)
    }

    @Test fun replacementAtSameAnchorSupersedesOldExpiryAndPreservesGeometry() {
        var now = 100L
        val store = SkydiveAnnotationStore { now }
        val target = SkydivePoint(.2, .3)
        store.applyCommand("p", SkydiveCommand.DrawPlatter(null, target, null, null, positioned = false), 480, 1056)
        store.applyCommand("a", SkydiveCommand.DrawLabel("a", target, "旧"), 480, 1056)
        val old = store.snapshot().first.last() as SkydiveAnnotationStore.DrawableItem.Label
        now += 500L
        store.applyCommand("b", SkydiveCommand.DrawLabel("b", target, "新"), 480, 1056)
        val new = store.snapshot().first.last() as SkydiveAnnotationStore.DrawableItem.Label
        assertFalse(store.expire(old.end))
        assertEquals(2, store.count())
        assertTrue(store.expire(new.end))
        assertTrue(store.snapshot().first.single() is SkydiveAnnotationStore.DrawableItem.Rect)
    }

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
                cmd = SkydiveCommand.DrawLabel(id = null, at = SkydivePoint(i / 150.0, 0.3), text = "item-$i"),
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
        assertEquals("正在定位按钮", store.snapshot().second?.text)
        assertTrue(store.removePreviewLabel("pv_1"))
        assertNull(store.snapshot().second)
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

    @Test fun decoupledNormalizedCenterAndPixelRadiusMapAccuratelyAcrossViewResolutions() {
        val store = SkydiveAnnotationStore()
        // Normalized center (0.5, 0.5) with wire-pixel radius 40.0 on 480x1056 stream (R10).
        val res = store.applyCommand(
            commandId = "c_mixed",
            cmd = SkydiveCommand.DrawCircle(
                id = "mixed_circle",
                center = SkydivePoint(0.5, 0.5),
                radius = 40.0,
            ),
            wireW = 480,
            wireH = 1056,
        )
        assertEquals(SkydiveAnnotationStore.ApplyResult.Ok(1, changed = true), res)
        val circle = store.snapshot().first.single() as SkydiveAnnotationStore.DrawableItem.Circle
        assertTrue(circle.normalizedCenter)
        assertFalse(circle.normalizedRadius)

        val (cx, cy) = SkydiveAnnotationStore.mapToView(
            pt = circle.center,
            normalized = circle.normalizedCenter,
            wireW = 480,
            wireH = 1056,
            viewW = 1260f,
            viewH = 2800f,
        )
        val rPx = SkydiveAnnotationStore.mapRadiusToView(
            radius = circle.radius,
            normalizedRadius = circle.normalizedRadius,
            wireW = 480,
            wireH = 1056,
            viewW = 1260f,
            viewH = 2800f,
        )
        // scale = min(1260/480=2.625, 2800/1056=2.6515) = 2.625 -> 40 * 2.625 = 105.0 (NOT 40 * 1260!).
        assertEquals(630f, cx, 0.01f)
        assertEquals(1400f, cy, 0.01f)
        assertEquals(105.0f, rPx, 0.05f)

        // Normalized radius 0.1 scales by min(viewW, viewH) = 1260 -> 126.0.
        val normR = SkydiveAnnotationStore.mapRadiusToView(
            radius = 0.1,
            normalizedRadius = true,
            wireW = 480,
            wireH = 1056,
            viewW = 1260f,
            viewH = 2800f,
        )
        assertEquals(126.0f, normR, 0.05f)
    }

    @Test fun storeCapsPointCountsAndTextLengthAndEraserBboxFiltersCleanly() {
        val store = SkydiveAnnotationStore()
        // R11: 900-point polyline truncated to MAX_POINTS_PER_STROKE (512).
        val hugePoints = (0 until 900).map { i -> SkydivePoint(10.0 + i * 0.2, 20.0) }
        val polyRes = store.applyCommand(
            commandId = "p_huge",
            cmd = SkydiveCommand.DrawPolyline(id = "huge", points = hugePoints),
            wireW = 480,
            wireH = 1056,
        )
        assertTrue(polyRes is SkydiveAnnotationStore.ApplyResult.Ok)
        val poly = store.snapshot().first.single() as SkydiveAnnotationStore.DrawableItem.Polyline
        assertEquals(SkydiveAnnotationStore.MAX_POINTS_PER_STROKE, poly.points.size)

        // R11: 900-char label truncated to MAX_TEXT_CHARS (512).
        val farLabelRes = store.applyCommand(
            commandId = "l_huge",
            cmd = SkydiveCommand.DrawLabel(id = "far_lbl", at = SkydivePoint(400.0, 900.0), text = "A".repeat(900)),
            wireW = 480,
            wireH = 1056,
        )
        assertTrue(farLabelRes is SkydiveAnnotationStore.ApplyResult.Ok)
        val lbl = store.snapshot().first.last() as SkydiveAnnotationStore.DrawableItem.Label
        assertEquals(SkydiveAnnotationStore.MAX_TEXT_CHARS, lbl.text.length)

        // Lock-free bbox-filtered eraser near (12, 20) removes polyline while keeping distant label at (400, 900).
        val eraseRes = store.applyCommand(
            commandId = "e_1",
            cmd = SkydiveCommand.DrawInk(
                id = null,
                tool = "eraser",
                gesture = "stroke",
                color = null,
                size = 20.0,
                points = (0 until 250).map { SkydivePoint(12.0, 20.0) },
                text = null,
            ),
            wireW = 480,
            wireH = 1056,
        )
        assertEquals(SkydiveAnnotationStore.ApplyResult.Ok(1, changed = true), eraseRes)
        assertEquals("far_lbl", store.snapshot().first.single().id)
    }
}
