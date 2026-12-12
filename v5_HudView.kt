package com.motohud.glasses

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.CornerPathEffect
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.BatteryManager
import android.view.View
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

class HudView(context: Context) : View(context) {

    private var state: HudState = HudBus.current
    private val timeFmt = SimpleDateFormat("HH:mm", Locale.getDefault())

    // Bang mau toi uu cho tam nen Micro-LED don sac xanh Rokid RV101 (Nen #000000 = Trong suot 100%)
    private val primaryGreen = Color.rgb(0, 255, 102)
    private val unitGreen = Color.rgb(0, 195, 80)
    private val dimClockGreen = Color.rgb(0, 148, 60)
    private val roadCurbColor = Color.rgb(0, 132, 54)
    private val roadLabelColor = Color.rgb(70, 255, 138)
    private val pastRouteColor = Color.rgb(0, 96, 40)
    private val ribbonHaloColor = Color.argb(72, 0, 255, 96)
    private val ribbonBodyColor = Color.rgb(0, 220, 88)
    private val ribbonCoreColor = Color.rgb(120, 255, 170)
    private val cursorLeftColor = Color.rgb(95, 255, 150)
    private val cursorRightColor = Color.rgb(0, 168, 66)
    private val segOffFillColor = Color.rgb(0, 52, 22)
    private val segOffStrokeColor = Color.rgb(0, 110, 45)

    private val boldFace = Typeface.create("sans-serif-medium", Typeface.BOLD)
    private val medFace = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    private val regFace = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)

    private val textHeroNum = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = primaryGreen
        typeface = boldFace
    }
    private val textUnit = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = unitGreen
        typeface = medFace
    }
    private val textMed = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = unitGreen
        typeface = medFace
    }
    private val textClock = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = dimClockGreen
        typeface = regFace
    }
    private val textRoadLabel = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = roadLabelColor
        typeface = boldFace
        textAlign = Paint.Align.CENTER
    }
    private val textRoadHalo = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        typeface = boldFace
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
        textAlign = Paint.Align.CENTER
    }

    private val roadCasingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = roadCurbColor
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val roadHollowCorePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val routePastPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = pastRouteColor
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val ribbonHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ribbonHaloColor
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val ribbonBodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ribbonBodyColor
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val ribbonCorePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ribbonCoreColor
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val arrowStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = primaryGreen
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val solidGreenFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = primaryGreen
        style = Paint.Style.FILL
    }
    private val segOffFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = segOffFillColor
        style = Paint.Style.FILL
    }
    private val segOffStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = segOffStrokeColor
        style = Paint.Style.STROKE
    }
    private val statusStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = unitGreen
        style = Paint.Style.STROKE
    }

    private val cursorShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
    }
    private val cursorLeftPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = cursorLeftColor
        style = Paint.Style.FILL
    }
    private val cursorRightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = cursorRightColor
        style = Paint.Style.FILL
    }
    private val cursorEdgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ribbonCoreColor
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
    }
    private val trailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    // Mat na Ellipse Vignette pha den SRC_OVER (khong can saveLayer, 4 canh tan mem 100% vao khong gian)
    private val unitRadialGradient = RadialGradient(
        0f,
        0f,
        1f,
        intArrayOf(
            Color.argb(0, 0, 0, 0),
            Color.argb(0, 0, 0, 0),
            Color.argb(135, 0, 0, 0),
            Color.argb(232, 0, 0, 0),
            Color.BLACK
        ),
        floatArrayOf(0f, 0.55f, 0.77f, 0.92f, 1.0f),
        Shader.TileMode.CLAMP
    )
    private val vignetteMatrix = Matrix()
    private val vignettePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = unitRadialGradient
    }
    private var cachedVigLeft = -1f
    private var cachedVigTop = -1f
    private var cachedVigRight = -1f
    private var cachedVigBottom = -1f

    fun updateState(newState: HudState) {
        state = newState
        postInvalidate()
    }

    override fun hasOverlappingRendering(): Boolean = false

    override fun onDraw(canvas: Canvas) {
        drawOntoCanvas(canvas, width.toFloat(), height.toFloat())
    }

    fun drawOntoCanvas(canvas: Canvas, w: Float, h: Float) {
        canvas.drawColor(Color.BLACK)
        if (state.standby || w <= 0f || h <= 0f) return

        val s = min(w / 480f, h / 640f).coerceAtLeast(0.70f)

        // Giu nguyen 70% tam nhin phia tren trong suot hoan toan
        val mainRowY = h * 0.706f
        val barTopY = h * 0.727f
        val subRowY = h * 0.778f
        val bottomRowY = h * 0.836f

        drawLeftInstrumentCluster(canvas, w, mainRowY, subRowY, bottomRowY, s)
        drawCenterGuidanceCluster(canvas, w, mainRowY, barTopY, subRowY, s)
        drawRightMap25DAndStatus(canvas, w, h, bottomRowY, s)
    }

    private fun drawLeftInstrumentCluster(
        canvas: Canvas,
        w: Float,
        mainRowY: Float,
        subRowY: Float,
        bottomRowY: Float,
        s: Float
    ) {
        val leftX = w * 0.026f

        // 1. Con so toc do co lon + don vi km/h nho gon sat chan dong
        textHeroNum.textSize = 35f * s
        textHeroNum.textAlign = Paint.Align.LEFT
        val spdStr = state.speedKmh.toString()
        canvas.drawText(spdStr, leftX, mainRowY, textHeroNum)

        val spdW = textHeroNum.measureText(spdStr)
        textUnit.textSize = 13f * s
        textUnit.textAlign = Paint.Align.LEFT
        canvas.drawText("km/h", leftX + spdW + 3.5f * s, mainRowY - 1.2f * s, textUnit)

        // 2. Co caro dich + Gio den du kien (ETA)
        textMed.textSize = 14.8f * s
        textMed.textAlign = Paint.Align.LEFT
        val etaLine = when {
            state.navigating && state.etaText.isNotBlank() -> state.etaText
            state.navigating && state.totalRemainMeters > 0.0 -> formatDistCompact(state.totalRemainMeters)
            else -> if (state.connected) "MotoHUD v5" else "Chờ ĐT..."
        }
        if (state.navigating) {
            drawCheckeredFlag(canvas, leftX + 0.5f * s, subRowY - 11.2f * s, 10.5f * s, 11.2f * s, s)
            canvas.drawText(etaLine, leftX + 15f * s, subRowY, textMed)
        } else {
            canvas.drawText(etaLine, leftX, subRowY, textMed)
        }

        // 3. Dong ho he thong diu nhe de khong nham voi gio ETA
        textClock.textSize = 13.8f * s
        textClock.textAlign = Paint.Align.LEFT
        canvas.drawText(timeFmt.format(Date()), leftX, bottomRowY, textClock)
    }

    private fun drawCheckeredFlag(
        canvas: Canvas,
        x: Float,
        y: Float,
        flagW: Float,
        totalH: Float,
        s: Float
    ) {
        statusStrokePaint.strokeWidth = 1.4f * s
        // Can co
        canvas.drawLine(x, y, x, y + totalH, statusStrokePaint)
        val clothH = totalH * 0.64f
        val rect = RectF(x, y, x + flagW, y + clothH)
        canvas.drawRect(rect, statusStrokePaint)
        // O caro 2x2
        val halfW = flagW * 0.5f
        val halfH = clothH * 0.5f
        canvas.drawRect(x, y, x + halfW, y + halfH, solidGreenFill)
        canvas.drawRect(x + halfW, y + halfH, x + flagW, y + clothH, solidGreenFill)
    }

    private fun drawCenterGuidanceCluster(
        canvas: Canvas,
        w: Float,
        mainRowY: Float,
        barTopY: Float,
        subRowY: Float,
        s: Float
    ) {
        val centerX = w * 0.438f

        if (!state.navigating) {
            textMed.textSize = 14.5f * s
            textMed.textAlign = Paint.Align.CENTER
            canvas.drawText(state.statusHint, centerX, subRowY, textMed)
            return
        }

        // 1. Mui ten bo goc + So khoang cach lon + Don vi nho
        val (distNum, distUnit) = splitDistParts(state.stepDistanceMeters)
        textHeroNum.textSize = 30.5f * s
        textHeroNum.textAlign = Paint.Align.LEFT
        textUnit.textSize = 14f * s
        textUnit.textAlign = Paint.Align.LEFT

        val numW = textHeroNum.measureText(distNum)
        val unitW = textUnit.measureText(distUnit)
        val iconSize = 24f * s
        val gapIcon = 8f * s
        val gapUnit = 3.8f * s
        val totalW = iconSize + gapIcon + numW + gapUnit + unitW
        val startX = centerX - totalW * 0.5f

        drawRoundedManeuverArrow(
            canvas = canvas,
            maneuver = state.maneuver,
            cx = startX + iconSize * 0.5f,
            cy = mainRowY - 9.5f * s,
            r = iconSize * 0.48f,
            s = s
        )
        val numX = startX + iconSize + gapIcon
        canvas.drawText(distNum, numX, mainRowY, textHeroNum)
        canvas.drawText(distUnit, numX + numW + gapUnit, mainRowY - 1.2f * s, textUnit)

        // 2. Thanh dem nguoc 6 phan doan (150m -> 0m)
        val segCount = 6
        val totalBarW = 122f * s
        val segGap = 3.6f * s
        val segW = (totalBarW - segGap * (segCount - 1)) / segCount
        val segH = 4.4f * s
        val segRadius = 2.2f * s
        val barLeft = centerX - totalBarW * 0.5f

        val ratio = (state.stepDistanceMeters / 150.0).coerceIn(0.0, 1.0)
        val litCount = if (state.stepDistanceMeters <= 5.0) 1 else ceil(ratio * segCount).toInt().coerceIn(1, segCount)
        segOffStrokePaint.strokeWidth = 1.0f * s

        for (i in 0 until segCount) {
            val sx0 = barLeft + i * (segW + segGap)
            val rect = RectF(sx0, barTopY, sx0 + segW, barTopY + segH)
            if (i < litCount) {
                canvas.drawRoundRect(rect, segRadius, segRadius, solidGreenFill)
            } else {
                canvas.drawRoundRect(rect, segRadius, segRadius, segOffFillPaint)
                canvas.drawRoundRect(rect, segRadius, segRadius, segOffStrokePaint)
            }
        }

        // 3. Ten duong / hem tu dong co chu vua khung truoc khi cat dau "..."
        val rawLine = state.instruction.ifBlank {
            state.streetName.ifBlank { "Đi thẳng theo tuyến" }
        }
        val maxSubW = w * 0.352f
        var fontSize = 15.2f * s
        val minFontSize = 11.4f * s
        textMed.textAlign = Paint.Align.CENTER
        textMed.textSize = fontSize
        while (fontSize > minFontSize && textMed.measureText(rawLine) > maxSubW) {
            fontSize -= 0.6f * s
            textMed.textSize = fontSize
        }
        val finalLine = ellipsize(rawLine, textMed, maxSubW)
        canvas.drawText(finalLine, centerX, subRowY, textMed)
    }

    private data class LabelCandidate(
        val name: String,
        val midX: Float,
        val midY: Float,
        val angleDeg: Float,
        val segLenPx: Float
    )

    private fun drawRightMap25DAndStatus(
        canvas: Canvas,
        w: Float,
        h: Float,
        bottomRowY: Float,
        s: Float
    ) {
        val boxLeft = w * 0.585f
        val boxRight = w * 0.992f
        val boxTop = h * 0.435f
        val boxBottom = h * 0.782f
        val boxW = boxRight - boxLeft
        val boxH = boxBottom - boxTop

        val hasCoords = state.userLat != 0.0 || state.userLng != 0.0
        if (state.navigating && hasCoords && (state.roads.isNotEmpty() || state.routePoints.size >= 2)) {
            val cx = boxLeft + boxW * 0.50f
            val cy = boxTop + boxH * 0.765f

            val cosLat = cos(Math.toRadians(state.userLat)).coerceAtLeast(0.2)
            val bearingRad = Math.toRadians(state.bearingDeg.toDouble())
            val cosB = cos(bearingRad)
            val sinB = sin(bearingRad)

            // Thong so phoi canh mat phang nghieng 2.5D (~48 do)
            val focal = 140.0
            val tiltK = 0.78
            val scaleY = (boxH * 0.73) / 92.0
            val scaleX = scaleY * 0.96

            fun toLocalMeters(lat: Double, lng: Double): Pair<Double, Double> {
                val dyNorth = (lat - state.userLat) * 111320.0
                val dxEast = (lng - state.userLng) * 111320.0 * cosLat
                val rotX = dxEast * cosB - dyNorth * sinB
                val rotY = dxEast * sinB + dyNorth * cosB
                return Pair(rotX, rotY)
            }

            fun projectMeters(rotX: Double, rotY: Double): Pair<Float, Float> {
                val denom = (focal + tiltK * rotY).coerceAtLeast(48.0)
                val persp = focal / denom
                val sx = cx + (rotX * scaleX * persp).toFloat()
                val sy = cy - (rotY * scaleY * persp).toFloat()
                return Pair(sx, sy)
            }

            canvas.save()
            canvas.clipRect(boxLeft, boxTop, boxRight, boxBottom)

            // 1. Gom toan bo luoi duong vao 1 Path chung de ve LONG DUONG DOI RONG RUOT thong nhau tai nga tu
            val allRoadsPath = Path()
            val bestLabels = LinkedHashMap<String, LabelCandidate>()

            for (road in state.roads) {
                val rPts = road.pts
                if (rPts.size < 2) continue
                var lastEndX = Float.NaN
                var lastEndY = Float.NaN

                for (i in 0 until rPts.size - 1) {
                    val (x0, y0) = toLocalMeters(rPts[i].lat, rPts[i].lng)
                    val (x1, y1) = toLocalMeters(rPts[i + 1].lat, rPts[i + 1].lng)
                    val clipped = clipSegment(x0, y0, x1, y1, -185.0, 185.0, -38.0, 225.0) ?: continue

                    val p0 = projectMeters(clipped[0], clipped[1])
                    val p1 = projectMeters(clipped[2], clipped[3])

                    if (hypot(p0.first - lastEndX, p0.second - lastEndY) < 0.8f) {
                        allRoadsPath.lineTo(p1.first, p1.second)
                    } else {
                        allRoadsPath.moveTo(p0.first, p0.second)
                        allRoadsPath.lineTo(p1.first, p1.second)
                    }
                    lastEndX = p1.first
                    lastEndY = p1.second

                    if (road.name.isNotBlank()) {
                        val mx = (p0.first + p1.first) * 0.5f
                        val my = (p0.second + p1.second) * 0.5f
                        if (mx in (boxLeft + 22f * s)..(boxRight - 22f * s) &&
                            my in (boxTop + 20f * s)..(boxBottom - 16f * s)
                        ) {
                            val dx = p1.first - p0.first
                            val dy = p1.second - p0.second
                            val segLen = hypot(dx, dy)
                            if (segLen >= 22f * s) {
                                var deg = Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())).toFloat()
                                if (deg > 90f) deg -= 180f
                                if (deg < -90f) deg += 180f
                                val prevBest = bestLabels[road.name]
                                if (prevBest == null || segLen > prevBest.segLenPx) {
                                    bestLabels[road.name] = LabelCandidate(road.name, mx, my, deg, segLen)
                                }
                            }
                        }
                    }
                }
            }

            if (!allRoadsPath.isEmpty) {
                roadCasingPaint.strokeWidth = 6.4f * s
                roadHollowCorePaint.strokeWidth = 3.4f * s
                canvas.drawPath(allRoadsPath, roadCasingPaint)
                canvas.drawPath(allRoadsPath, roadHollowCorePaint)
            }

            // 2. Ve DAI BANG LO TRINH 2.5D (Chieu vuong goc len doan gan nhat de khong bi nhay doan)
            if (state.routePoints.size >= 2) {
                val localPts = Array(state.routePoints.size) { idx ->
                    toLocalMeters(state.routePoints[idx].lat, state.routePoints[idx].lng)
                }

                var bestSeg = 0
                var bestDistSq = Double.MAX_VALUE
                var bestProjX = localPts[0].first
                var bestProjY = localPts[0].second

                for (i in 0 until localPts.size - 1) {
                    val ax = localPts[i].first
                    val ay = localPts[i].second
                    val bx = localPts[i + 1].first
                    val by = localPts[i + 1].second
                    val vx = bx - ax
                    val vy = by - ay
                    val lenSq = vx * vx + vy * vy
                    val t = if (lenSq > 0.01) ((-ax * vx - ay * vy) / lenSq).coerceIn(0.0, 1.0) else 0.0
                    val qx = ax + t * vx
                    val qy = ay + t * vy
                    val dSq = qx * qx + qy * qy
                    if (dSq < bestDistSq) {
                        bestDistSq = dSq
                        bestSeg = i
                        bestProjX = qx
                        bestProjY = qy
                    }
                }

                // Vach mo phia sau xe
                val pastPath = Path()
                val startBack = (bestSeg - 18).coerceAtLeast(0)
                var lastPastX = Float.NaN
                var lastPastY = Float.NaN
                for (i in startBack..bestSeg) {
                    val ax = localPts[i].first
                    val ay = localPts[i].second
                    val bx = if (i == bestSeg) bestProjX else localPts[i + 1].first
                    val by = if (i == bestSeg) bestProjY else localPts[i + 1].second
                    val c = clipSegment(ax, ay, bx, by, -185.0, 185.0, -38.0, 225.0) ?: continue
                    val p0 = projectMeters(c[0], c[1])
                    val p1 = projectMeters(c[2], c[3])
                    if (hypot(p0.first - lastPastX, p0.second - lastPastY) < 0.8f) {
                        pastPath.lineTo(p1.first, p1.second)
                    } else {
                        pastPath.moveTo(p0.first, p0.second)
                        pastPath.lineTo(p1.first, p1.second)
                    }
                    lastPastX = p1.first
                    lastPastY = p1.second
                }
                if (!pastPath.isEmpty) {
                    routePastPaint.strokeWidth = 3.0f * s
                    canvas.drawPath(pastPath, routePastPaint)
                }

                // Dai bang 3 lop phia truoc dau xe
                val aheadPath = Path()
                val anchorX = if (bestDistSq <= 400.0) 0.0 else bestProjX
                val anchorY = if (bestDistSq <= 400.0) 0.0 else bestProjY
                val maxAhead = (bestSeg + 140).coerceAtMost(localPts.size - 1)
                var curAx = anchorX
                var curAy = anchorY
                var lastAheadX = Float.NaN
                var lastAheadY = Float.NaN

                for (i in (bestSeg + 1)..maxAhead) {
                    val bx = localPts[i].first
                    val by = localPts[i].second
                    val c = clipSegment(curAx, curAy, bx, by, -185.0, 185.0, -38.0, 225.0)
                    if (c != null) {
                        val p0 = projectMeters(c[0], c[1])
                        val p1 = projectMeters(c[2], c[3])
                        if (hypot(p0.first - lastAheadX, p0.second - lastAheadY) < 0.8f) {
                            aheadPath.lineTo(p1.first, p1.second)
                        } else {
                            aheadPath.moveTo(p0.first, p0.second)
                            aheadPath.lineTo(p1.first, p1.second)
                        }
                        lastAheadX = p1.first
                        lastAheadY = p1.second
                    }
                    curAx = bx
                    curAy = by
                }

                if (!aheadPath.isEmpty) {
                    ribbonHaloPaint.strokeWidth = 11.2f * s
                    ribbonBodyPaint.strokeWidth = 6.2f * s
                    ribbonCorePaint.strokeWidth = 2.6f * s
                    canvas.drawPath(aheadPath, ribbonHaloPaint)
                    canvas.drawPath(aheadPath, ribbonBodyPaint)
                    canvas.drawPath(aheadPath, ribbonCorePaint)
                }
            }

            // 3. Nhan ten duong xoay nghieng co vien den tach nen
            textRoadLabel.textSize = 10.6f * s
            textRoadHalo.textSize = 10.6f * s
            textRoadHalo.strokeWidth = 2.8f * s
            val sortedLabels = bestLabels.values.sortedByDescending { it.segLenPx }
            val drawnCenters = ArrayList<Pair<Float, Float>>(3)
            for (cand in sortedLabels) {
                if (drawnCenters.size >= 3) break
                if (hypot(cand.midX - cx, cand.midY - cy) < 24f * s) continue
                if (drawnCenters.any { hypot(cand.midX - it.first, cand.midY - it.second) < 40f * s }) continue

                drawnCenters.add(Pair(cand.midX, cand.midY))
                val shortLabel = ellipsize(cand.name, textRoadLabel, 84f * s)
                canvas.save()
                canvas.translate(cand.midX, cand.midY)
                canvas.rotate(cand.angleDeg)
                canvas.drawText(shortLabel, 0f, -4.8f * s, textRoadHalo)
                canvas.drawText(shortLabel, 0f, -4.8f * s, textRoadLabel)
                canvas.restore()
            }

            // 4. Phu Vignette Ellipse lam tan mem toan bo 4 mep luoi duong vao khong gian
            if (cachedVigLeft != boxLeft || cachedVigTop != boxTop ||
                cachedVigRight != boxRight || cachedVigBottom != boxBottom
            ) {
                cachedVigLeft = boxLeft
                cachedVigTop = boxTop
                cachedVigRight = boxRight
                cachedVigBottom = boxBottom
                vignetteMatrix.reset()
                vignetteMatrix.setScale(boxW * 0.50f, boxH * 0.50f)
                vignetteMatrix.postTranslate(boxLeft + boxW * 0.50f, boxTop + boxH * 0.52f)
                unitRadialGradient.setLocalMatrix(vignetteMatrix)
            }
            canvas.drawRect(boxLeft, boxTop, boxRight, boxBottom, vignettePaint)
            canvas.restore()

            // 5. Ve CON TRO PHI THUYEN 3D 2 MANG SANG - TOI + VET DUOI DINH HUONG
            draw3DVehicleCursor(canvas, cx, cy, s)
        }

        drawBottomRightStatus(canvas, w, bottomRowY, s)
    }

    private fun draw3DVehicleCursor(canvas: Canvas, cx: Float, cy: Float, s: Float) {
        val tailTop = cy + 4.5f * s
        val tailBot = cy + 20f * s
        val tailHalfW = 4.2f * s
        trailPaint.shader = LinearGradient(
            cx,
            tailTop,
            cx,
            tailBot,
            Color.argb(95, 0, 255, 102),
            Color.TRANSPARENT,
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(cx - tailHalfW, tailTop, cx + tailHalfW, tailBot, trailPaint)

        val tipY = cy - 13.5f * s
        val wingHalfW = 11.8f * s
        val wingBaseY = cy + 9.5f * s
        val spineNotchY = cy + 4.6f * s

        val fullOutline = Path().apply {
            moveTo(cx, tipY)
            lineTo(cx - wingHalfW, wingBaseY)
            lineTo(cx, spineNotchY)
            lineTo(cx + wingHalfW, wingBaseY)
            close()
        }
        val leftFacet = Path().apply {
            moveTo(cx, tipY)
            lineTo(cx - wingHalfW, wingBaseY)
            lineTo(cx, spineNotchY)
            close()
        }
        val rightFacet = Path().apply {
            moveTo(cx, tipY)
            lineTo(cx, spineNotchY)
            lineTo(cx + wingHalfW, wingBaseY)
            close()
        }

        cursorShadowPaint.strokeWidth = 2.8f * s
        canvas.drawPath(fullOutline, cursorShadowPaint)
        canvas.drawPath(leftFacet, cursorLeftPaint)
        canvas.drawPath(rightFacet, cursorRightPaint)

        cursorEdgePaint.strokeWidth = 1.1f * s
        canvas.drawPath(fullOutline, cursorEdgePaint)
    }

    private fun drawBottomRightStatus(canvas: Canvas, w: Float, bottomRowY: Float, s: Float) {
        val batPct = readBatteryPercent()
        val rightEdge = w * 0.974f

        textMed.textSize = 14.5f * s
        textMed.textAlign = Paint.Align.RIGHT
        val pctStr = batPct.toString()
        canvas.drawText(pctStr, rightEdge, bottomRowY, textMed)
        val pctW = textMed.measureText(pctStr)

        val batW = 8.4f * s
        val batH = 13.2f * s
        val batRight = rightEdge - pctW - 4.8f * s
        val batLeft = batRight - batW
        val batBottom = bottomRowY - 0.5f * s
        val batTop = batBottom - batH

        statusStrokePaint.strokeWidth = 1.4f * s
        canvas.drawRoundRect(RectF(batLeft, batTop, batRight, batBottom), 1.6f * s, 1.6f * s, statusStrokePaint)
        canvas.drawRect(
            batLeft + batW * 0.25f,
            batTop - 1.8f * s,
            batRight - batW * 0.25f,
            batTop,
            solidGreenFill
        )

        val innerPad = 1.6f * s
        val maxFillH = (batH - innerPad * 2f).coerceAtLeast(1f)
        val fillH = maxFillH * (batPct / 100f)
        canvas.drawRect(
            batLeft + innerPad,
            batBottom - innerPad - fillH,
            batRight - innerPad,
            batBottom - innerPad,
            solidGreenFill
        )

        val barsRight = batLeft - 6.8f * s
        val barW = 2.3f * s
        val barGap = 2.0f * s
        for (i in 0..3) {
            val bh = (4.0f + i * 2.7f) * s
            val bx = barsRight - (3 - i) * (barW + barGap) - barW
            val byTop = batBottom - bh
            val paint = if (state.connected) solidGreenFill else routePastPaint
            canvas.drawRoundRect(RectF(bx, byTop, bx + barW, batBottom), 1f * s, 1f * s, paint)
        }
    }

    private fun drawRoundedManeuverArrow(
        canvas: Canvas,
        maneuver: String,
        cx: Float,
        cy: Float,
        r: Float,
        s: Float
    ) {
        arrowStrokePaint.strokeWidth = 3.5f * s
        arrowStrokePaint.pathEffect = CornerPathEffect(4.5f * s)
        val p = Path()
        when (maneuver) {
            "left", "sharp left" -> {
                p.moveTo(cx + r * 0.30f, cy + r * 0.95f)
                p.lineTo(cx + r * 0.30f, cy - r * 0.15f)
                p.lineTo(cx - r * 0.78f, cy - r * 0.15f)
                canvas.drawPath(p, arrowStrokePaint)
                drawArrowHead(canvas, cx - r * 0.98f, cy - r * 0.15f, 180f, r * 0.50f)
            }
            "right", "sharp right" -> {
                p.moveTo(cx - r * 0.30f, cy + r * 0.95f)
                p.lineTo(cx - r * 0.30f, cy - r * 0.15f)
                p.lineTo(cx + r * 0.78f, cy - r * 0.15f)
                canvas.drawPath(p, arrowStrokePaint)
                drawArrowHead(canvas, cx + r * 0.98f, cy - r * 0.15f, 0f, r * 0.50f)
            }
            "slight left" -> {
                p.moveTo(cx + r * 0.22f, cy + r * 0.95f)
                p.lineTo(cx + r * 0.22f, cy + r * 0.08f)
                p.lineTo(cx - r * 0.62f, cy - r * 0.72f)
                canvas.drawPath(p, arrowStrokePaint)
                drawArrowHead(canvas, cx - r * 0.76f, cy - r * 0.86f, 225f, r * 0.48f)
            }
            "slight right" -> {
                p.moveTo(cx - r * 0.22f, cy + r * 0.95f)
                p.lineTo(cx - r * 0.22f, cy + r * 0.08f)
                p.lineTo(cx + r * 0.62f, cy - r * 0.72f)
                canvas.drawPath(p, arrowStrokePaint)
                drawArrowHead(canvas, cx + r * 0.76f, cy - r * 0.86f, 315f, r * 0.48f)
            }
            "uturn" -> {
                arrowStrokePaint.pathEffect = null
                p.moveTo(cx + r * 0.45f, cy + r * 0.95f)
                p.lineTo(cx + r * 0.45f, cy - r * 0.30f)
                p.arcTo(RectF(cx - r * 0.45f, cy - r * 0.90f, cx + r * 0.45f, cy + r * 0.10f), 0f, -180f)
                p.lineTo(cx - r * 0.45f, cy + r * 0.45f)
                canvas.drawPath(p, arrowStrokePaint)
                drawArrowHead(canvas, cx - r * 0.45f, cy + r * 0.70f, 90f, r * 0.45f)
            }
            "roundabout" -> {
                arrowStrokePaint.pathEffect = null
                canvas.drawCircle(cx, cy + r * 0.12f, r * 0.45f, arrowStrokePaint)
                p.moveTo(cx, cy - r * 0.33f)
                p.lineTo(cx, cy - r * 0.85f)
                canvas.drawPath(p, arrowStrokePaint)
                drawArrowHead(canvas, cx, cy - r * 1.02f, 270f, r * 0.42f)
            }
            "arrive" -> {
                arrowStrokePaint.pathEffect = null
                canvas.drawCircle(cx, cy, r * 0.56f, arrowStrokePaint)
                canvas.drawCircle(cx, cy, r * 0.24f, solidGreenFill)
            }
            else -> {
                p.moveTo(cx, cy + r * 0.95f)
                p.lineTo(cx, cy - r * 0.68f)
                canvas.drawPath(p, arrowStrokePaint)
                drawArrowHead(canvas, cx, cy - r * 0.96f, 270f, r * 0.50f)
            }
        }
        arrowStrokePaint.pathEffect = null
    }

    private fun drawArrowHead(canvas: Canvas, tipX: Float, tipY: Float, angleDeg: Float, size: Float) {
        val rad = Math.toRadians(angleDeg.toDouble())
        val a1 = rad + Math.toRadians(144.0)
        val a2 = rad - Math.toRadians(144.0)
        val path = Path().apply {
            moveTo(tipX, tipY)
            lineTo(tipX + (cos(a1) * size).toFloat(), tipY + (sin(a1) * size).toFloat())
            lineTo(tipX + (cos(a2) * size).toFloat(), tipY + (sin(a2) * size).toFloat())
            close()
        }
        canvas.drawPath(path, solidGreenFill)
    }

    private fun clipSegment(
        x0: Double,
        y0: Double,
        x1: Double,
        y1: Double,
        minX: Double,
        maxX: Double,
        minY: Double,
        maxY: Double
    ): DoubleArray? {
        var t0 = 0.0
        var t1 = 1.0
        val dx = x1 - x0
        val dy = y1 - y0

        fun clipEdge(p: Double, q: Double): Boolean {
            if (p == 0.0) return q >= 0.0
            val r = q / p
            if (p < 0.0) {
                if (r > t1) return false
                if (r > t0) t0 = r
            } else {
                if (r < t0) return false
                if (r < t1) t1 = r
            }
            return true
        }

        if (!clipEdge(-dx, x0 - minX)) return null
        if (!clipEdge(dx, maxX - x0)) return null
        if (!clipEdge(-dy, y0 - minY)) return null
        if (!clipEdge(dy, maxY - y0)) return null
        if (t0 > t1) return null

        return doubleArrayOf(
            x0 + t0 * dx,
            y0 + t0 * dy,
            x0 + t1 * dx,
            y0 + t1 * dy
        )
    }

    private fun readBatteryPercent(): Int {
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val lvl = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: 100
        return lvl.coerceIn(0, 100)
    }

    private fun splitDistParts(m: Double): Pair<String, String> = when {
        m >= 1000.0 -> Pair(String.format(Locale.US, "%.1f", m / 1000.0), "km")
        else -> Pair(m.toInt().coerceAtLeast(0).toString(), "mét")
    }

    private fun formatDistCompact(m: Double): String = when {
        m >= 1000.0 -> String.format(Locale.US, "%.1f km", m / 1000.0)
        else -> "${m.toInt().coerceAtLeast(0)} m"
    }

    private fun ellipsize(text: String, paint: Paint, maxW: Float): String {
        if (paint.measureText(text) <= maxW) return text
        var end = text.length
        while (end > 1 && paint.measureText(text.substring(0, end) + "…") > maxW) {
            end--
        }
        return text.substring(0, end).trimEnd() + "…"
    }
}
