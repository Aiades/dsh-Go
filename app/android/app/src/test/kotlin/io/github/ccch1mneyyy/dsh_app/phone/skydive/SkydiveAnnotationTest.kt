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

    @Test fun identicalAnchoredCalloutsRefreshInPlaceWithoutStackingDuplicates() {
        var now = 1_000L
        val store = SkydiveAnnotationStore { now }
        store.applyCommand(
            "lbl_1",
            SkydiveCommand.DrawLabel(id = "a", at = SkydivePoint(0.2, 0.3), text = "点击这里！"),
            480,
            1056,
        )
        val first = store.snapshot().first.single() as SkydiveAnnotationStore.DrawableItem.Label
        now += 900L
        // Different id and slightly shifted anchor, same normalized text within 3500ms -> updates in place.
        store.applyCommand(
            "lbl_2",
            SkydiveCommand.DrawLabel(id = "b", at = SkydivePoint(0.24, 0.32), text = "点击这里"),
            480,
            1056,
        )
        assertEquals(1, store.count())
        val updated = store.snapshot().first.single() as SkydiveAnnotationStore.DrawableItem.Label
        assertEquals("preserves original start so bubble does not flash", first.start, updated.start)
        assertEquals(SkydivePoint(0.24, 0.32), updated.at)
        assertTrue("extends reading lifetime on refresh", updated.end > first.end)
    }

    @Test fun eightDirectionCalloutPlacerAvoidsCollisionsForSixClusteredCalloutsWithoutSwallowing() {
        val area = SkydiveLabelArea(24f, 80f, 1056f, 2200f)
        val placed = ArrayList<PlacementBox>()
        for (i in 0 until SkydiveCallouts.MAX_VISIBLE_CALLOUTS) {
            val box = area.placeAvoiding(
                x = 540f,
                y = 1000f,
                w = 220f,
                h = 64f,
                gap = 48f,
                occupied = placed,
                clearance = 12f,
            )
            // Every box stays strictly inside the safe area.
            assertTrue("left in bounds", box.left >= area.left - 0.1f)
            assertTrue("top in bounds", box.top >= area.top - 0.1f)
            assertTrue("right in bounds", box.right <= area.right + 0.1f)
            assertTrue("bottom in bounds", box.bottom <= area.bottom + 0.1f)
            // Zero pairwise overlaps across all 6 simultaneously visible clustered callouts.
            for (prev in placed) {
                assertEquals("callout $i must not overlap existing callout", 0f, box.overlapArea(prev, clearance = 0f), 0.01f)
            }
            placed += box
        }
        assertEquals(6, placed.size)
    }

    @Test fun anchoredStreamingCalloutGrowsInPlaceAndFinalizesWithoutFlash() {
        var now = 2_000L
        val store = SkydiveAnnotationStore { now }
        assertTrue(store.upsertStreamingCallout("cmd_stream", SkydivePoint(0.4, 0.5), "正在", textStyle = "title"))
        val first = store.snapshot().first.single() as SkydiveAnnotationStore.DrawableItem.Label
        assertTrue(first.streaming)
        assertEquals("title", first.textStyle)
        assertEquals(2_000L, first.start)

        now += 150L
        assertTrue(store.upsertStreamingCallout("cmd_stream", SkydivePoint(0.4, 0.5), "正在定位按钮", textStyle = "title"))
        val second = store.snapshot().first.single() as SkydiveAnnotationStore.DrawableItem.Label
        assertEquals(1, store.count())
        assertEquals(2_000L, second.start)
        assertEquals("正在定位按钮", second.text)

        now += 200L
        val res = store.applyCommand(
            "cmd_stream",
            SkydiveCommand.DrawLabel(
                id = "lbl_final",
                at = SkydivePoint(0.4, 0.5),
                text = "正在定位按钮！",
                style = SkydiveCommandStyle(color = "cyan", textStyle = "title"),
            ),
            480,
            1056,
        )
        assertTrue(res is SkydiveAnnotationStore.ApplyResult.Ok)
        assertEquals(1, store.count())
        val finalized = store.snapshot().first.single() as SkydiveAnnotationStore.DrawableItem.Label
        assertFalse(finalized.streaming)
        assertEquals("preserves streaming start on finalize", 2_000L, finalized.start)
        assertEquals(CalloutTypography.TITLE, classifyCalloutTypography(finalized.textStyle))
        assertEquals(CalloutTypography.MONO, classifyCalloutTypography("code"))
        assertEquals(CalloutTypography.CAPTION, classifyCalloutTypography("footnote"))

        // Cancelling an active streaming callout removes it cleanly.
        assertTrue(store.upsertStreamingCallout("cmd_cancel", SkydivePoint(0.6, 0.6), "临时"))
        assertEquals(2, store.count())
        assertTrue(store.cancelStreamingCallout("cmd_cancel"))
        assertEquals(1, store.count())
    }

    @Test fun tolerantInkToolsPlatterDurationAndDrawAngleWorkAndEraseCleanly() {
        var now = 3_000L
        val store = SkydiveAnnotationStore { now }

        // Platter preserves size/fill and relaxes reading time up to 14s for structured cards.
        val longCard = "步骤一：打开设置\n步骤二：进入电池与性能\n" + "详细说明内容".repeat(35)
        store.applyCommand(
            "p_card",
            SkydiveCommand.DrawPlatter(
                id = "card_1",
                at = SkydivePoint(0.5, 0.4),
                size = SkydiveSize(0.7, 0.25),
                text = longCard,
                style = SkydiveCommandStyle(fill = "#1E293B", color = "#38BDF8", textStyle = "mono"),
            ),
            480,
            1056,
        )
        val platter = store.snapshot().first.single() as SkydiveAnnotationStore.DrawableItem.Label
        assertTrue(platter.isPlatter)
        assertEquals(0xFF1E293B.toInt(), platter.fillColor)
        assertEquals("mono", platter.textStyle)
        assertEquals(SkydiveSize(0.7, 0.25), platter.preferredSize)
        assertTrue(platter.end - platter.start in 10_000L..14_000L)

        // Tolerant ink tools: highlighter -> pen2, dashed -> pen3, arrow -> arrowEnd, laser -> auto-TTL, unanchored text -> caption.
        store.applyCommand("hi", SkydiveCommand.DrawInk(null, "highlighter", "stroke", "yellow", 6.0, listOf(SkydivePoint(0.1, 0.2), SkydivePoint(0.4, 0.2)), null), 480, 1056)
        store.applyCommand("da", SkydiveCommand.DrawInk(null, "dashed", "stroke", "cyan", 4.0, listOf(SkydivePoint(0.1, 0.3), SkydivePoint(0.4, 0.3)), null), 480, 1056)
        store.applyCommand("ar", SkydiveCommand.DrawInk(null, "arrow", "stroke", "green", 4.0, listOf(SkydivePoint(0.1, 0.4), SkydivePoint(0.4, 0.4)), null), 480, 1056)
        store.applyCommand("la", SkydiveCommand.DrawInk(null, "laser", "stroke", "red", 4.0, listOf(SkydivePoint(0.1, 0.5), SkydivePoint(0.4, 0.5)), null), 480, 1056)
        val unanchoredTextRes = store.applyCommand("ut", SkydiveCommand.DrawInk(null, "text", "stroke", "white", null, emptyList(), "无坐标也能成功"), 480, 1056)
        assertTrue(unanchoredTextRes is SkydiveAnnotationStore.ApplyResult.Ok)
        assertEquals("无坐标也能成功", store.snapshot().second?.text)

        val polys = store.snapshot().first.filterIsInstance<SkydiveAnnotationStore.DrawableItem.Polyline>()
        assertEquals(listOf("pen2", "pen3", "pen", "laser"), polys.map { it.tool })
        assertTrue(polys[2].arrowEnd)
        assertNotNull(polys[3].expiresAtMs)

        // Laser stroke expires cleanly after LASER_TTL_MS.
        assertTrue(store.expire(now + SkydiveAnnotationStore.LASER_TTL_MS + 10L))
        assertFalse(store.snapshot().first.any { it is SkydiveAnnotationStore.DrawableItem.Polyline && it.tool == "laser" })

        // DrawAngle parses & erases cleanly.
        val angRes = store.applyCommand(
            "ang_1",
            SkydiveCommand.DrawAngle(
                id = "a1",
                vertex = SkydivePoint(200.0, 400.0),
                from = SkydivePoint(300.0, 400.0),
                to = SkydivePoint(200.0, 300.0),
                radius = 40.0,
                startDegrees = null,
                endDegrees = null,
                label = "90°",
            ),
            480,
            1056,
        )
        assertTrue(angRes is SkydiveAnnotationStore.ApplyResult.Ok)
        val angle = store.snapshot().first.filterIsInstance<SkydiveAnnotationStore.DrawableItem.Angle>().single()
        assertEquals("90°", angle.label)
        store.applyCommand("er", SkydiveCommand.DrawInk(null, "eraser", "stroke", null, 24.0, listOf(SkydivePoint(200.0, 400.0)), null), 480, 1056)
        assertTrue(store.snapshot().first.none { it is SkydiveAnnotationStore.DrawableItem.Angle })
    }
}
