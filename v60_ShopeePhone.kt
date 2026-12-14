package com.motohud.phone

import android.content.Context
import android.os.Handler
import android.os.PowerManager
import org.json.JSONArray
import org.json.JSONObject
import java.text.Normalizer
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

object PocketWakeEngine {
  private var wakeLock: PowerManager.WakeLock? = null

  @Synchronized
  fun start(ctx: Context) {
    if (wakeLock?.isHeld == true) return
    try {
      val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager
      wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MotoHUD:PocketV61Lock")?.apply {
        setReferenceCounted(false)
        acquire()
      }
    } catch (_: Exception) {}
  }

  @Synchronized
  fun stop() {
    try {
      if (wakeLock?.isHeld == true) wakeLock?.release()
    } catch (_: Exception) {}
    wakeLock = null
  }
}

object ShopeeMapEngine {
  data class AlignedPose(val lat: Double, val lng: Double, val bearingDeg: Float)

  private val DIAC_RE = Regex("""\p{InCombiningDiacriticalMarks}+""")
  private val NON_ALNUM = Regex("""[^a-z0-9/\s]""")
  private val SP_RE = Regex("""\s+""")
  private val TARGET_RE = Regex("""(?:vào|sang|về hướng|hướng|onto|toward|towards)\s+(.+)$""", RegexOption.IGNORE_CASE)
  private val ALLEY_RE = Regex("""^(hem|ngo|ngach)\s+(\d+[a-z0-9/]*)""")

  @Volatile private var trailLat = 0.0
  @Volatile private var trailLng = 0.0
  @Volatile private var smoothBrg = 0f
  @Volatile private var hasBrg = false
  @Volatile private var curRoadNorm = ""
  @Volatile private var lastSnapLat = 0.0
  @Volatile private var lastSnapLng = 0.0

  @Volatile private var gateKey = ""
  @Volatile private var lockedBranchLat = 0.0
  @Volatile private var lockedBranchLng = 0.0
  @Volatile private var gateAnchorLat = 0.0
  @Volatile private var gateAnchorLng = 0.0

  fun updateCourseAndLock(
    rawLat: Double,
    rawLng: Double,
    hasGpsBrg: Boolean,
    gpsBrg: Float,
    speedMps: Float,
    accM: Float,
    roads: List<RoadPoly>
  ): AlignedPose {
    if (rawLat == 0.0 && rawLng == 0.0) return AlignedPose(rawLat, rawLng, smoothBrg)

    var vecBrg: Float? = null
    if (trailLat == 0.0 && trailLng == 0.0) {
      trailLat = rawLat; trailLng = rawLng
    } else {
      val dTrail = fastM(trailLat, trailLng, rawLat, rawLng)
      if (dTrail in 2.2..220.0) {
        vecBrg = brg(trailLat, trailLng, rawLat, rawLng)
        val keep = 1.1 / dTrail
        trailLat = rawLat - (rawLat - trailLat) * keep
        trailLng = rawLng - (rawLng - trailLng) * keep
      } else if (dTrail > 220.0) {
        trailLat = rawLat; trailLng = rawLng
      }
    }

    val rawCourse: Float? = when {
      hasGpsBrg && speedMps >= 1.5f && accM <= 22f -> {
        if (vecBrg != null) ((gpsBrg + signedDelta(gpsBrg, vecBrg) * 0.35f) + 360f) % 360f else gpsBrg
      }
      vecBrg != null -> vecBrg
      else -> null
    }

    val pool = if (roads.isNotEmpty()) roads else OfflineRoadDb.queryAround(rawLat, rawLng, 350)
    val cosLat = cos(Math.toRadians(rawLat)).coerceAtLeast(0.2)

    if (rawCourse != null) {
      if (!hasBrg) {
        smoothBrg = rawCourse
        hasBrg = true
      } else {
        // Kiem tra xem vector chuyen dong moi co khop voi nhanh hem cat ngang tai giao lo khong
        var branchTurnMatch = false
        for (r in pool) {
          val rn = normVn(r.name)
          val pts = r.pts
          for (i in 0 until pts.size - 1) {
            val pr = projWithOvershoot(rawLat, rawLng, pts[i], pts[i + 1], cosLat)
            if (pr.perpM > 11.0 || pr.overshootM > 2.4) continue
            val sb = brg(pts[i].lat, pts[i].lng, pts[i + 1].lat, pts[i + 1].lng)
            val rb = (sb + 180f) % 360f
            val alignNew = min(angDiff(rawCourse, sb), angDiff(rawCourse, rb))
            val diffOld = min(angDiff(smoothBrg, sb), angDiff(smoothBrg, rb))
            if (alignNew <= 30f && (diffOld >= 32f || (curRoadNorm.isNotBlank() && rn != curRoadNorm))) {
              branchTurnMatch = true
              break
            }
          }
          if (branchTurnMatch) break
        }
        val err = signedDelta(smoothBrg, rawCourse)
        val alpha = when {
          branchTurnMatch -> 0.84f
          abs(err) <= 20f -> 0.44f
          else -> 0.22f
        }
        smoothBrg = ((smoothBrg + err * alpha) + 360f) % 360f
      }
    }

    if (pool.isEmpty()) return AlignedPose(rawLat, rawLng, smoothBrg)

    // Khoa 100% vao tim duong dang chay (nha ngay khi vuot dau mut > 2.5m de khong bao gio dinh goc cua!)
    var bestLat = rawLat; var bestLng = rawLng; var bestTan = smoothBrg
    var bestNorm = ""; var bestSc = Double.MAX_VALUE; var matched = false

    for (r in pool) {
      val pts = r.pts
      if (pts.size < 2) continue
      val rn = normVn(r.name)
      for (i in 0 until pts.size - 1) {
        val pr = projWithOvershoot(rawLat, rawLng, pts[i], pts[i + 1], cosLat)
        if (pr.perpM > 15.0 || pr.overshootM > 2.5) continue
        val fb = brg(pts[i].lat, pts[i].lng, pts[i + 1].lat, pts[i + 1].lng)
        val rb = (fb + 180f) % 360f
        val df = angDiff(smoothBrg, fb)
        val dr = angDiff(smoothBrg, rb)
        val ma = if (df <= dr) df else dr
        if (ma > 48f) continue
        val segTan = if (df <= dr) fb else rb

        val sameStick = if (curRoadNorm.isNotBlank() && rn == curRoadNorm && pr.overshootM <= 0.6 &&
          (rawCourse == null || angDiff(rawCourse, segTan) <= 28f)) -6.0 else 0.0
        val contStick = if (lastSnapLat != 0.0 && fastM(pr.lat, pr.lng, lastSnapLat, lastSnapLng) <= 14.0 &&
          pr.overshootM <= 0.8) -3.5 else 0.0
        val sc = pr.perpM + ma * 0.36 + pr.overshootM * 2.5 + sameStick + contStick
        if (sc < bestSc) {
          bestSc = sc; bestLat = pr.lat; bestLng = pr.lng
          bestTan = segTan; bestNorm = rn; matched = true
        }
      }
    }

    if (!matched) return AlignedPose(rawLat, rawLng, smoothBrg)
    curRoadNorm = bestNorm
    lastSnapLat = bestLat
    lastSnapLng = bestLng
    val lockedBrg = ((smoothBrg + signedDelta(smoothBrg, bestTan) * 0.82f) + 360f) % 360f
    return AlignedPose(bestLat, bestLng, lockedBrg)
  }

  fun buildShopeeGuidancePath(
    uLat: Double,
    uLng: Double,
    brgDeg: Float,
    stepDistM: Double,
    man: String,
    roads: List<RoadPoly>
  ): List<LatLng> {
    val fullPts = GraphRouteMatcher.activeFullRoutePoints
    if (fullPts.size >= 2) {
      sliceFixedRoute(fullPts, uLat, uLng, brgDeg)?.let { return it }
    }

    val cosLat = cos(Math.toRadians(uLat)).coerceAtLeast(0.2)
    val pool = if (roads.isNotEmpty()) roads else OfflineRoadDb.queryAround(uLat, uLng, 600)
    val targetNorm = extractTarget(GraphRouteMatcher.latestInstructionHint)
    val hasTurn = man in setOf("left", "sharp left", "slight left", "right", "sharp right", "slight right", "uturn")
    val effStep = if (stepDistM > 2.5) stepDistM else 40.0

    val gKey = "$man|$targetNorm"
    if (gKey != gateKey) {
      gateKey = gKey
      lockedBranchLat = 0.0; lockedBranchLng = 0.0
      gateAnchorLat = 0.0; gateAnchorLng = 0.0
    }

    if (pool.isEmpty()) return buildCleanForwardHook(uLat, uLng, brgDeg, effStep, man, hasTurn, cosLat)

    // Bat dau CHINH XAC tai doan duong sat mui xe (perpM <= 16m)
    var sR = -1; var sS = 0; var sFwd = true; var sPt = LatLng(uLat, uLng); var bestSc = Double.MAX_VALUE
    for (r in pool.indices) {
      val pts = pool[r].pts
      val rn = normVn(pool[r].name)
      val stick = if (curRoadNorm.isNotBlank() && rn == curRoadNorm) -6.0 else 0.0
      for (i in 0 until pts.size - 1) {
        val pr = projWithOvershoot(uLat, uLng, pts[i], pts[i + 1], cosLat)
        if (pr.perpM > 16.0 || pr.overshootM > 2.6) continue
        val fb = brg(pts[i].lat, pts[i].lng, pts[i + 1].lat, pts[i + 1].lng)
        val rb = (fb + 180f) % 360f
        val df = angDiff(brgDeg, fb); val dr = angDiff(brgDeg, rb)
        val ma = if (df <= dr) df else dr
        if (ma > 48f) continue
        val sc = pr.perpM + ma * 0.36 + pr.overshootM * 2.0 + stick
        if (sc < bestSc) {
          bestSc = sc; sR = r; sS = i; sFwd = df <= dr; sPt = LatLng(pr.lat, pr.lng)
        }
      }
    }

    if (sR < 0) return buildCleanForwardHook(uLat, uLng, brgDeg, effStep, man, hasTurn, cosLat)

    val sPts = pool[sR].pts
    val initBrg = if (sFwd) brg(sPts[sS].lat, sPts[sS].lng, sPts[sS + 1].lat, sPts[sS + 1].lng)
                  else brg(sPts[sS + 1].lat, sPts[sS + 1].lng, sPts[sS].lat, sPts[sS].lng)

    val maxTrace = if (hasTurn && effStep <= 170.0) (effStep + 22.0).coerceIn(14.0, 190.0) else 135.0
    val tracedPts = ArrayList<LatLng>(28).apply { add(sPt) }
    val tracedDist = ArrayList<Double>(28).apply { add(0.0) }
    val tracedBrg = ArrayList<Float>(28).apply { add(initBrg) }
    val vis = HashSet<Int>().apply { add(sR) }

    var cR = sR; var cFwd = sFwd; var cI = if (sFwd) sS + 1 else sS
    var accM = 0.0; var lastP = sPt; var lastB = initBrg

    while (accM < maxTrace) {
      val cPts = pool[cR].pts
      val cNorm = normVn(pool[cR].name)
      while (if (cFwd) cI < cPts.size else cI >= 0) {
        val np = cPts[cI]
        val sd = fastM(lastP.lat, lastP.lng, np.lat, np.lng)
        if (sd > 0.4) {
          val segB = brg(lastP.lat, lastP.lng, np.lat, np.lng)
          if (accM > 4.0 && cNorm.isBlank() && angDiff(lastB, segB) > 50f) {
            accM = maxTrace; break
          }
          lastB = segB
          if (accM + sd >= maxTrace) {
            val rt = ((maxTrace - accM) / sd).coerceIn(0.0, 1.0)
            lastP = LatLng(lastP.lat + (np.lat - lastP.lat) * rt, lastP.lng + (np.lng - lastP.lng) * rt)
            accM = maxTrace
            tracedPts.add(lastP); tracedDist.add(accM); tracedBrg.add(lastB); break
          }
          accM += sd; lastP = np
          tracedPts.add(np); tracedDist.add(accM); tracedBrg.add(lastB)
        }
        cI += if (cFwd) 1 else -1
      }
      if (accM >= maxTrace) break

      var nR = -1; var nF = true; var nI = 0; var bSc = Double.MAX_VALUE
      for (cand in pool.indices) {
        if (cand in vis) continue
        val cp = pool[cand].pts; if (cp.size < 2) continue
        val same = cNorm.isNotBlank() && cNorm == normVn(pool[cand].name)
        val maxA = if (same) 60f else 34f
        for (v in cp.indices) {
          val dn = fastM(lastP.lat, lastP.lng, cp[v].lat, cp[v].lng)
          if (dn > 12.0) continue
          for (df in listOf(true, false)) {
            val si = if (df) v + 1 else v - 1
            if (si !in cp.indices) continue
            if (fastM(cp[v].lat, cp[v].lng, cp[si].lat, cp[si].lng) < 1.0) continue
            val ang = angDiff(lastB, brg(cp[v].lat, cp[v].lng, cp[si].lat, cp[si].lng))
            if (ang > maxA) continue
            val sc = dn + ang * 0.65 + (if (same) -24.0 else 0.0)
            if (sc < bSc) { bSc = sc; nR = cand; nF = df; nI = si }
          }
        }
      }
      if (nR < 0) break
      vis.add(nR); cR = nR; cFwd = nF; cI = nI
    }

    // Uu tien 1: Khop chinh xac ten duong/hem trong thong bao Google Maps
    if (hasTurn && effStep <= 170.0 && targetNorm.length >= 3 && tracedPts.size >= 2) {
      findExactNamedBranch(tracedPts, tracedDist, tracedBrg, effStep, man, targetNorm, pool)?.let { return it }
    }

    // Uu tien 2: Neu khong co ten hem, chi re vao nhanh hem that NEU giao lo do ro rang duy nhat (khong nhay qua lai)
    if (hasTurn && effStep in 4.0..115.0 && tracedPts.size >= 2) {
      findUnambiguousAlleyBranch(tracedPts, tracedDist, tracedBrg, effStep, man, sR, pool)?.let { return it }
    }

    // Uu tien 3: Cat vach sang dung cu ly + moc cua ngan 5.5m nam gon tren duong (khong chia 14m sang nha dan!)
    var cutM = if (hasTurn && effStep <= 150.0) effStep.coerceIn(6.0, 150.0) else 115.0
    if (hasTurn && effStep <= 150.0 && gateAnchorLat != 0.0) {
      val dAnc = fastM(sPt.lat, sPt.lng, gateAnchorLat, gateAnchorLng)
      if (dAnc in 4.0..160.0 && abs(dAnc - effStep) <= 18.0) {
        cutM = dAnc * 0.72 + effStep * 0.28
      }
    }

    val out = ArrayList<LatLng>(tracedPts.size + 3)
    var endB = initBrg; var reached = 0.0
    for (i in tracedPts.indices) {
      val d = tracedDist[i]
      if (d <= cutM || i == 0) {
        out.add(tracedPts[i]); endB = tracedBrg[i]; reached = d
      } else {
        val p0 = tracedPts[i - 1]; val p1 = tracedPts[i]; val d0 = tracedDist[i - 1]
        val rt = ((cutM - d0) / (d - d0).coerceAtLeast(0.1)).coerceIn(0.0, 1.0)
        out.add(LatLng(p0.lat + (p1.lat - p0.lat) * rt, p0.lng + (p1.lng - p0.lng) * rt))
        endB = tracedBrg[i]; reached = cutM; break
      }
    }
    if (reached + 3.0 < cutM && out.isNotEmpty()) {
      val tip = out.last(); val rem = (cutM - reached).coerceIn(3.0, 120.0)
      val rd = Math.toRadians(endB.toDouble())
      out.add(LatLng(tip.lat + (rem * cos(rd)) / 111320.0, tip.lng + (rem * sin(rd)) / (111320.0 * cosLat)))
    }
    if (hasTurn && effStep <= 145.0 && out.isNotEmpty()) {
      val tip = out.last()
      gateAnchorLat = tip.lat; gateAnchorLng = tip.lng
      val turnDeg = when (man) {
        "left", "sharp left" -> -88f; "slight left" -> -45f
        "right", "sharp right" -> 88f; "slight right" -> 45f
        "uturn" -> -165f; else -> 0f
      }
      if (turnDeg != 0f) {
        val tr = Math.toRadians(((endB + turnDeg + 360f) % 360f).toDouble())
        out.add(LatLng(tip.lat + (5.5 * cos(tr)) / 111320.0, tip.lng + (5.5 * sin(tr)) / (111320.0 * cosLat)))
      }
    }
    return if (out.size >= 2) out else buildCleanForwardHook(uLat, uLng, brgDeg, cutM, man, hasTurn, cosLat)
  }

  private fun findExactNamedBranch(
    tPts: List<LatLng>,
    tDist: List<Double>,
    tBrg: List<Float>,
    targetM: Double,
    man: String,
    tNorm: String,
    pool: List<RoadPoly>
  ): List<LatLng>? {
    val hasLock = lockedBranchLat != 0.0
    val minW = (targetM - 26.0).coerceAtLeast(0.0)
    val maxW = targetM + 26.0
    var bestSc = Double.MAX_VALUE; var bestK = -1; var bestBranch: List<LatLng>? = null

    for (r in pool.indices) {
      if (!isExactStreetMatch(normVn(pool[r].name), tNorm)) continue
      val rp = pool[r].pts; if (rp.size < 2) continue
      for (k in 1 until tPts.size) {
        val dAlong = tDist[k]
        val nearLock = hasLock && fastM(tPts[k].lat, tPts[k].lng, lockedBranchLat, lockedBranchLng) <= 14.0
        if (!nearLock && (dAlong < minW || dAlong > maxW)) continue
        for (v in rp.indices) {
          val dj = fastM(tPts[k].lat, tPts[k].lng, rp[v].lat, rp[v].lng)
          if (dj > 14.0) continue
          for (df in listOf(true, false)) {
            val bt = collectPts(rp, v, df, 65.0)
            if (bt.size < 2) continue
            val lp = bt[min(2, bt.lastIndex)]
            val st = signedDelta(tBrg[k], brg(bt[0].lat, bt[0].lng, lp.lat, lp.lng))
            val ok = when (man) {
              "left", "sharp left", "slight left" -> st in -165f..-12f
              "right", "sharp right", "slight right" -> st in 12f..165f
              "uturn" -> abs(st) >= 115f
              else -> false
            }
            if (!ok) continue
            val lockB = if (hasLock && fastM(bt[0].lat, bt[0].lng, lockedBranchLat, lockedBranchLng) <= 12.0) -90.0 else 0.0
            val sc = abs(dAlong - targetM) + dj * 1.1 + lockB
            if (sc < bestSc) { bestSc = sc; bestK = k; bestBranch = bt }
          }
        }
      }
    }
    if (bestK < 1 || bestBranch == null) return null
    lockedBranchLat = bestBranch!![0].lat; lockedBranchLng = bestBranch!![0].lng
    return mergeTracedAndBranch(tPts, bestK, bestBranch!!)
  }

  private fun findUnambiguousAlleyBranch(
    tPts: List<LatLng>,
    tDist: List<Double>,
    tBrg: List<Float>,
    targetM: Double,
    man: String,
    curR: Int,
    pool: List<RoadPoly>
  ): List<LatLng>? {
    data class Cand(val k: Int, val dAlong: Double, val sc: Double, val bt: List<LatLng>)
    val cands = ArrayList<Cand>()
    val hasLock = lockedBranchLat != 0.0

    for (k in 1 until tPts.size) {
      val dAlong = tDist[k]
      val nearLock = hasLock && fastM(tPts[k].lat, tPts[k].lng, lockedBranchLat, lockedBranchLng) <= 10.0
      if (!nearLock && abs(dAlong - targetM) > 15.0) continue
      for (r in pool.indices) {
        if (r == curR) continue
        val rp = pool[r].pts; if (rp.size < 2) continue
        for (v in rp.indices) {
          val dj = fastM(tPts[k].lat, tPts[k].lng, rp[v].lat, rp[v].lng)
          if (dj > 8.5) continue
          for (df in listOf(true, false)) {
            val bt = collectPts(rp, v, df, 32.0)
            if (bt.size < 2) continue
            val lp = bt[min(2, bt.lastIndex)]
            val st = signedDelta(tBrg[k], brg(bt[0].lat, bt[0].lng, lp.lat, lp.lng))
            val ok = when (man) {
              "left", "sharp left" -> st in -155f..-32f
              "right", "sharp right" -> st in 32f..155f
              "slight left" -> st in -75f..-15f
              "slight right" -> st in 15f..75f
              else -> false
            }
            if (!ok) continue
            val lockB = if (hasLock && fastM(bt[0].lat, bt[0].lng, lockedBranchLat, lockedBranchLng) <= 10.0) -60.0 else 0.0
            cands.add(Cand(k, dAlong, abs(dAlong - targetM) + dj + lockB, bt))
          }
        }
      }
    }
    if (cands.isEmpty()) return null
    cands.sortBy { it.sc }
    val win = cands.first()
    // Neu co 2 hem khac nhau nam cach nhau > 8m trong cung cua so 15m va chua khoa -> khong doan mo!
    if (!hasLock) {
      val rival = cands.firstOrNull { fastM(it.bt[0].lat, it.bt[0].lng, win.bt[0].lat, win.bt[0].lng) > 8.0 }
      if (rival != null) return null
    }
    lockedBranchLat = win.bt[0].lat; lockedBranchLng = win.bt[0].lng
    return mergeTracedAndBranch(tPts, win.k, win.bt)
  }

  private fun mergeTracedAndBranch(tPts: List<LatLng>, cutK: Int, branch: List<LatLng>): List<LatLng>? {
    val out = ArrayList<LatLng>(cutK + branch.size + 1)
    for (i in 0..cutK) out.add(tPts[i])
    for (bp in branch) {
      if (fastM(out.last().lat, out.last().lng, bp.lat, bp.lng) > 0.6) out.add(bp)
    }
    return if (out.size >= 2) out else null
  }

  private fun collectPts(pts: List<LatLng>, sIdx: Int, fwd: Boolean, maxM: Double): List<LatLng> {
    val out = ArrayList<LatLng>(12); var pv = pts[sIdx]; out.add(pv); var acc = 0.0
    var i = if (fwd) sIdx + 1 else sIdx - 1
    while (i in pts.indices && acc < maxM) {
      val nx = pts[i]; val d = fastM(pv.lat, pv.lng, nx.lat, nx.lng)
      if (d > 0.5) {
        if (acc + d >= maxM) {
          val r = ((maxM - acc) / d).coerceIn(0.0, 1.0)
          out.add(LatLng(pv.lat + (nx.lat - pv.lat) * r, pv.lng + (nx.lng - pv.lng) * r)); break
        }
        out.add(nx); acc += d; pv = nx
      }
      i += if (fwd) 1 else -1
    }
    return out
  }

  private fun sliceFixedRoute(pts: List<LatLng>, uLat: Double, uLng: Double, brgDeg: Float): List<LatLng>? {
    val cosLat = cos(Math.toRadians(uLat)).coerceAtLeast(0.2)
    var bI = -1; var bPt = LatLng(uLat, uLng); var bSc = Double.MAX_VALUE
    for (i in 0 until pts.size - 1) {
      val pr = projWithOvershoot(uLat, uLng, pts[i], pts[i + 1], cosLat)
      if (pr.perpM > 32.0 || pr.overshootM > 6.0) continue
      val ad = angDiff(brgDeg, brg(pts[i].lat, pts[i].lng, pts[i + 1].lat, pts[i + 1].lng))
      if (ad > 75f) continue
      val sc = pr.perpM + ad * 0.30
      if (sc < bSc) { bSc = sc; bI = i; bPt = LatLng(pr.lat, pr.lng) }
    }
    if (bI < 0) return null
    val sl = ArrayList<LatLng>(32).apply { add(bPt) }
    var acc = 0.0; var pv = bPt
    for (k in (bI + 1) until pts.size) {
      val d = fastM(pv.lat, pv.lng, pts[k].lat, pts[k].lng)
      if (d > 0.5) {
        sl.add(pts[k]); acc += d; pv = pts[k]
        if (acc >= 180.0) break
      }
    }
    return if (sl.size >= 2) sl else null
  }

  private fun buildCleanForwardHook(
    uLat: Double,
    uLng: Double,
    brgDeg: Float,
    stepM: Double,
    man: String,
    hasTurn: Boolean,
    cosLat: Double
  ): List<LatLng> {
    val d = (if (hasTurn) stepM else 95.0).coerceIn(8.0, 130.0)
    val rd = Math.toRadians(brgDeg.toDouble())
    val tip = LatLng(uLat + (d * cos(rd)) / 111320.0, uLng + (d * sin(rd)) / (111320.0 * cosLat))
    val out = ArrayList<LatLng>(3).apply { add(LatLng(uLat, uLng)); add(tip) }
    if (hasTurn && stepM <= 135.0) {
      val td = if (man.contains("left") || man == "uturn") -88f else 88f
      val tr = Math.toRadians(((brgDeg + td + 360f) % 360f).toDouble())
      out.add(LatLng(tip.lat + (5.5 * cos(tr)) / 111320.0, tip.lng + (5.5 * sin(tr)) / (111320.0 * cosLat)))
    }
    return out
  }

  fun sliceAlleysForGlasses(uLat: Double, uLng: Double, pool: List<RoadPoly>): List<RoadPoly> {
    if (pool.isEmpty()) return emptyList()
    val cosLat = cos(Math.toRadians(uLat)).coerceAtLeast(0.2)
    val near = ArrayList<Pair<Double, RoadPoly>>(56)
    for (r in pool) {
      if (r.pts.size < 2) continue
      var minD = Double.MAX_VALUE
      for (i in 0 until r.pts.size - 1) {
        val pr = projWithOvershoot(uLat, uLng, r.pts[i], r.pts[i + 1], cosLat)
        if (pr.perpM < minD) minD = pr.perpM
      }
      if (minD <= 210.0) {
        near.add(Pair(minD + (if (r.name.isNotBlank()) -5.0 else 0.0), r))
      }
    }
    return near.sortedBy { it.first }.take(34).map { it.second }
  }

  private data class ProjOv(val lat: Double, val lng: Double, val perpM: Double, val overshootM: Double)

  private fun projWithOvershoot(uLa: Double, uLo: Double, a: LatLng, b: LatLng, cosLat: Double): ProjOv {
    val ax = (a.lng - uLo) * 111320.0 * cosLat; val ay = (a.lat - uLa) * 111320.0
    val vx = (b.lng - uLo) * 111320.0 * cosLat - ax; val vy = (b.lat - uLa) * 111320.0 - ay
    val l2 = vx * vx + vy * vy
    if (l2 <= 0.04) return ProjOv(a.lat, a.lng, hypot(ax, ay), 0.0)
    val segLen = sqrt(l2)
    val tRaw = (-ax * vx - ay * vy) / l2
    val ov = when {
      tRaw > 1.0 -> (tRaw - 1.0) * segLen
      tRaw < 0.0 -> (-tRaw) * segLen
      else -> 0.0
    }
    val t = tRaw.coerceIn(0.0, 1.0)
    return ProjOv(a.lat + t * (b.lat - a.lat), a.lng + t * (b.lng - a.lng), hypot(ax + t * vx, ay + t * vy), ov)
  }

  private fun extractTarget(inst: String): String {
    if (inst.isBlank()) return ""
    val cl = inst.lines().firstOrNull().orEmpty().trim()
    val m = TARGET_RE.find(cl) ?: return ""
    return normVn(m.groupValues.getOrNull(1).orEmpty().substringBefore("(").substringBefore("•").trim())
  }

  private fun isExactStreetMatch(rN: String, tN: String): Boolean {
    if (rN.length < 3 || tN.length < 3) return false
    if (rN == tN) return true
    val ta = ALLEY_RE.find(tN)?.value
    if (ta != null) return rN == ta || rN.startsWith("$ta ") || rN.startsWith("$ta/")
    if (ALLEY_RE.containsMatchIn(rN)) return false
    return rN == tN || rN.endsWith(" $tN") || tN.endsWith(" $rN")
  }

  private fun normVn(s: String): String {
    if (s.isBlank()) return ""
    val nfd = Normalizer.normalize(s.lowercase().replace('đ', 'd'), Normalizer.Form.NFD)
    val st = SP_RE.replace(NON_ALNUM.replace(DIAC_RE.replace(nfd, ""), " "), " ").trim()
    for (p in listOf("duong ", "pho ", "quoc lo ", "tinh lo ")) {
      if (st.startsWith(p) && !st.startsWith("duong so ")) return st.removePrefix(p).trim()
    }
    return st
  }

  fun fastM(a1: Double, o1: Double, a2: Double, o2: Double): Double =
    hypot((o2 - o1) * 111320.0 * cos(Math.toRadians((a1 + a2) * 0.5)), (a2 - a1) * 111320.0)

  fun brg(a1: Double, o1: Double, a2: Double, o2: Double): Float {
    val p1 = Math.toRadians(a1); val p2 = Math.toRadians(a2); val dl = Math.toRadians(o2 - o1)
    return ((Math.toDegrees(atan2(sin(dl) * cos(p2), cos(p1) * sin(p2) - sin(p1) * cos(p2) * cos(dl))) + 360.0) % 360.0).toFloat()
  }

  fun angDiff(a: Float, b: Float): Float {
    val d = abs(a - b) % 360f
    return if (d > 180f) 360f - d else d
  }

  fun signedDelta(f: Float, t: Float): Float {
    var d = (t - f) % 360f
    if (d > 180f) d -= 360f
    if (d < -180f) d += 360f
    return d
  }
}

object RealAlleyDemo {
  private data class DemoLeg(val pts: List<LatLng>, val turnMan: String, val turnInst: String, val roadLabel: String)
  private data class DemoFrame(
    val lat: Double,
    val lng: Double,
    val brg: Float,
    val spdKmh: Int,
    val distTurnM: Double,
    val man: String,
    val inst: String,
    val road: String,
    val guidePts: List<LatLng>
  )

  @Volatile var isRunning = false; private set
  private var tickRunnable: Runnable? = null
  private var activeHandler: Handler? = null

  fun start(bt: BtClient, handler: Handler, onStatus: (String) -> Unit) {
    stop()
    isRunning = true
    activeHandler = handler

    val baseLat = 10.83550
    val baseLng = 106.64460
    val pool = OfflineRoadDb.queryAround(baseLat, baseLng, 480)
    val legs = buildConnectedRealLegs(pool, baseLat, baseLng)
    val allRoutePts = ArrayList<LatLng>()
    val legEndPtIdx = IntArray(legs.size)
    for (li in legs.indices) {
      for (p in legs[li].pts) {
        if (allRoutePts.isEmpty() || ShopeeMapEngine.fastM(allRoutePts.last().lat, allRoutePts.last().lng, p.lat, p.lng) > 0.3) {
          allRoutePts.add(p)
        }
      }
      legEndPtIdx[li] = allRoutePts.lastIndex
    }

    val frames = buildFramesFromLegs(legs, allRoutePts, legEndPtIdx)
    val effectivePool = if (pool.isNotEmpty()) pool else legs.map { RoadPoly(it.roadLabel, it.pts) }

    var lastMapLat = 0.0
    var lastMapLng = 0.0
    fun pushSlicedMap(la: Double, lo: Double) {
      if (lastMapLat != 0.0 && ShopeeMapEngine.fastM(la, lo, lastMapLat, lastMapLng) < 35.0) return
      lastMapLat = la; lastMapLng = lo
      val sliced = ShopeeMapEngine.sliceAlleysForGlasses(la, lo, effectivePool)
      val waysArr = JSONArray()
      for (r in sliced) {
        val pa = JSONArray()
        for (p in r.pts) { pa.put(p.lat); pa.put(p.lng) }
        waysArr.put(JSONObject().put("n", r.name).put("p", pa))
      }
      bt.send(JSONObject().put("type", "map").put("ways", waysArr))
    }

    var idx = 0
    var smoothB = frames.first().brg
    val r = object : Runnable {
      override fun run() {
        if (!isRunning) return
        val f = frames[idx]
        if (idx == 0) {
          smoothB = f.brg; lastMapLat = 0.0; lastMapLng = 0.0
        } else {
          smoothB = ((smoothB + ShopeeMapEngine.signedDelta(smoothB, f.brg) * 0.58f) + 360f) % 360f
        }
        pushSlicedMap(f.lat, f.lng)

        val ptsArr = JSONArray()
        for (gp in f.guidePts) { ptsArr.put(gp.lat); ptsArr.put(gp.lng) }

        bt.send(
          JSONObject()
            .put("type", "nav")
            .put("spd", f.spdKmh)
            .put("eta", "Demo v6.1")
            .put("rem", (frames.size - idx) * 1.2)
            .put("dist", f.distTurnM)
            .put("inst", f.inst)
            .put("road", f.road)
            .put("man", f.man)
            .put("lat", f.lat)
            .put("lng", f.lng)
            .put("brg", smoothB.toDouble())
            .put("pts", ptsArr)
        )
        onStatus("[v6.1] ${f.inst} (${f.distTurnM.toInt()}m)")
        idx = (idx + 1) % frames.size
        handler.postDelayed(this, 200L)
      }
    }
    tickRunnable = r
    handler.post(r)
  }

  private fun buildConnectedRealLegs(pool: List<RoadPoly>, cLat: Double, cLng: Double): List<DemoLeg> {
    if (pool.isNotEmpty()) {
      val namedStarts = pool.indices.sortedBy { idx ->
        val r = pool[idx]
        val d = r.pts.minOf { ShopeeMapEngine.fastM(cLat, cLng, it.lat, it.lng) }
        d + (if (r.name.isNotBlank()) -40.0 else 0.0)
      }.take(18)

      for (sIdx in namedStarts) {
        for (sFwd in listOf(true, false)) {
          tryChain(pool, sIdx, sFwd)?.let { if (it.size >= 2) return it }
        }
      }
    }
    // Du phong neu thieu file Offline: tao luoi duong kem 3 nhanh re khop 100%
    val cosL = cos(Math.toRadians(cLat))
    fun pt(e: Double, n: Double) = LatLng(cLat + n / 111320.0, cLng + e / (111320.0 * cosL))
    return listOf(
      DemoLeg(listOf(pt(0.0, 0.0), pt(0.0, 60.0)), "right", "Rẽ phải vào Hẻm 695 Tân Sơn", "Phạm Văn Bạch"),
      DemoLeg(listOf(pt(0.0, 60.0), pt(45.0, 60.0)), "left", "Rẽ trái vào hẻm thông", "Hẻm 695 Tân Sơn"),
      DemoLeg(listOf(pt(45.0, 60.0), pt(45.0, 110.0)), "straight", "Đi thẳng tới điểm giao", "Hẻm thông")
    )
  }

  private fun tryChain(pool: List<RoadPoly>, startR: Int, startFwd: Boolean): List<DemoLeg>? {
    val used = HashSet<Int>().apply { add(startR) }
    val legsPts = ArrayList<List<LatLng>>()
    val legsNames = ArrayList<String>()

    var curR = startR
    var curV = if (startFwd) 0 else pool[startR].pts.lastIndex
    var curFwd = startFwd

    repeat(4) {
      val rPts = pool[curR].pts
      val sub = ArrayList<LatLng>()
      sub.add(rPts[curV])
      var acc = 0.0
      var i = if (curFwd) curV + 1 else curV - 1
      var chosenNextR = -1; var chosenNextV = 0; var chosenNextFwd = true

      while (i in rPts.indices) {
        val prev = sub.last(); val cur = rPts[i]
        acc += ShopeeMapEngine.fastM(prev.lat, prev.lng, cur.lat, cur.lng)
        sub.add(cur)
        if (acc >= 32.0) {
          val inBrg = ShopeeMapEngine.brg(prev.lat, prev.lng, cur.lat, cur.lng)
          for (cand in pool.indices) {
            if (cand in used) continue
            val cp = pool[cand].pts; if (cp.size < 2) continue
            for (v in cp.indices) {
              if (ShopeeMapEngine.fastM(cur.lat, cur.lng, cp[v].lat, cp[v].lng) > 4.2) continue
              for (nf in listOf(true, false)) {
                val remCheck = measureRemain(cp, v, nf)
                if (remCheck < 28.0) continue
                val nIdx = if (nf) v + 1 else v - 1
                val outBrg = ShopeeMapEngine.brg(cp[v].lat, cp[v].lng, cp[nIdx].lat, cp[nIdx].lng)
                val turnAng = abs(ShopeeMapEngine.signedDelta(inBrg, outBrg))
                if (turnAng in 38f..142f) {
                  chosenNextR = cand; chosenNextV = v; chosenNextFwd = nf; break
                }
              }
              if (chosenNextR >= 0) break
            }
            if (chosenNextR >= 0) break
          }
          if (chosenNextR >= 0 || acc >= 95.0) break
        }
        i += if (curFwd) 1 else -1
      }

      if (sub.size >= 2 && acc >= 25.0) {
        legsPts.add(sub)
        legsNames.add(pool[curR].name.ifBlank { "Hẻm nhánh" })
      }
      if (chosenNextR < 0) return@repeat
      used.add(chosenNextR)
      curR = chosenNextR; curV = chosenNextV; curFwd = chosenNextFwd
    }

    if (legsPts.size < 2) return null
    // Han dinh giao lo khit 0.00m va sinh chi dan re chinh xac theo goc that
    val out = ArrayList<DemoLeg>(legsPts.size)
    for (k in legsPts.indices) {
      val pts = ArrayList(legsPts[k])
      if (k > 0) pts[0] = legsPts[k - 1].last()
      if (k < legsPts.lastIndex) {
        val nxt = legsPts[k + 1]
        val bIn = ShopeeMapEngine.brg(pts[pts.size - 2].lat, pts[pts.size - 2].lng, pts.last().lat, pts.last().lng)
        val bOut = ShopeeMapEngine.brg(pts.last().lat, pts.last().lng, nxt[1].lat, nxt[1].lng)
        val sd = ShopeeMapEngine.signedDelta(bIn, bOut)
        val man = when {
          sd <= -105f -> "sharp left"
          sd < -25f -> "left"
          sd >= 105f -> "sharp right"
          sd > 25f -> "right"
          else -> "straight"
        }
        val verb = when (man) {
          "sharp left" -> "Rẽ gấp trái vào"
          "left" -> "Rẽ trái vào"
          "sharp right" -> "Rẽ gấp phải vào"
          "right" -> "Rẽ phải vào"
          else -> "Đi thẳng vào"
        }
        out.add(DemoLeg(pts, man, "$verb ${legsNames[k + 1]}", legsNames[k]))
      } else {
        out.add(DemoLeg(pts, "straight", "Đi thẳng tới điểm giao hàng", legsNames[k]))
      }
    }
    return out
  }

  private fun measureRemain(pts: List<LatLng>, v: Int, fwd: Boolean): Double {
    var d = 0.0; var p = pts[v]; var i = if (fwd) v + 1 else v - 1
    while (i in pts.indices && d < 40.0) {
      d += ShopeeMapEngine.fastM(p.lat, p.lng, pts[i].lat, pts[i].lng)
      p = pts[i]; i += if (fwd) 1 else -1
    }
    return d
  }

  private fun buildFramesFromLegs(legs: List<DemoLeg>, allPts: List<LatLng>, legEndIdx: IntArray): List<DemoFrame> {
    val frames = ArrayList<DemoFrame>(180)
    var globalSegBase = 0
    for (li in legs.indices) {
      val leg = legs[li]
      val totalLegM = (0 until leg.pts.size - 1).sumOf {
        ShopeeMapEngine.fastM(leg.pts[it].lat, leg.pts[it].lng, leg.pts[it + 1].lat, leg.pts[it + 1].lng)
      }
      var accLeg = 0.0
      for (si in 0 until leg.pts.size - 1) {
        val a = leg.pts[si]; val b = leg.pts[si + 1]
        val segLen = ShopeeMapEngine.fastM(a.lat, a.lng, b.lat, b.lng)
        if (segLen < 0.4) continue
        val segBrg = ShopeeMapEngine.brg(a.lat, a.lng, b.lat, b.lng)
        var d = 0.0
        while (d < segLen) {
          val remTurn = (totalLegM - (accLeg + d)).coerceAtLeast(0.0)
          val spdKmh = if (remTurn < 11.0 || accLeg + d < 5.0) 11 else 26
          val stepM = (spdKmh / 3.6) * 0.20
          val r = (d / segLen).coerceIn(0.0, 1.0)
          val curPt = LatLng(a.lat + (b.lat - a.lat) * r, a.lng + (b.lng - a.lng) * r)

          // Cat vach sang doc theo dung tim duong that phia truoc (khong bao gio tach khoi mui xe!)
          val gPts = ArrayList<LatLng>(20).apply { add(curPt) }
          var gAcc = 0.0; var gPrev = curPt
          val startNextVertex = (globalSegBase + si + 1).coerceAtMost(allPts.lastIndex)
          for (gi in startNextVertex until allPts.size) {
            val stepG = ShopeeMapEngine.fastM(gPrev.lat, gPrev.lng, allPts[gi].lat, allPts[gi].lng)
            if (stepG > 0.4) {
              gPts.add(allPts[gi]); gAcc += stepG; gPrev = allPts[gi]
              if (gAcc >= 95.0) break
            }
          }
          frames.add(DemoFrame(curPt.lat, curPt.lng, segBrg, spdKmh, remTurn, leg.turnMan, leg.turnInst, leg.roadLabel, gPts))
          d += stepM
        }
        accLeg += segLen
      }
      globalSegBase = legEndIdx[li]
    }
    return frames
  }

  fun stop() {
    isRunning = false
    tickRunnable?.let { activeHandler?.removeCallbacks(it) }
    tickRunnable = null
  }
}
// === HET FILE V6.1 CLEAN PHONE ===
