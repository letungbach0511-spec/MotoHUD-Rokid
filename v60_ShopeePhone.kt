package com.motohud.phone

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.text.Normalizer
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

object PocketImuEngine : SensorEventListener {
  private var wakeLock: PowerManager.WakeLock? = null
  private var sensorMgr: SensorManager? = null
  private var imuThread: HandlerThread? = null
  private var started = false

  private var gx = 0f; private var gy = 0f; private var gz = 9.81f
  private var hasGrav = false
  private var lastGyroNs = 0L

  @Volatile var fusedBrg: Float = 0f; private set
  @Volatile var hasHeading: Boolean = false; private set
  @Volatile var yawRateDps: Float = 0f; private set
  @Volatile var recentTurnDeg: Float = 0f; private set
  @Volatile var lastTurnActiveMs: Long = 0L; private set

  @Synchronized
  fun start(ctx: Context) {
    if (started) return
    started = true
    try {
      val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager
      wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MotoHUD:PocketV6Lock")?.apply {
        setReferenceCounted(false)
        acquire()
      }
    } catch (_: Exception) {}

    try {
      val sm = ctx.getSystemService(Context.SENSOR_SERVICE) as? SensorManager ?: return
      sensorMgr = sm
      val ht = HandlerThread("MotoHudPocketImu").apply { start() }
      imuThread = ht
      val h = Handler(ht.looper)
      sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let {
        sm.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME, h)
      }
      sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE)?.let {
        sm.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME, h)
      }
    } catch (_: Exception) {}
  }

  @Synchronized
  fun stop() {
    started = false
    try { sensorMgr?.unregisterListener(this) } catch (_: Exception) {}
    sensorMgr = null
    try { imuThread?.quitSafely() } catch (_: Exception) {}
    imuThread = null
    try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) {}
    wakeLock = null
    hasGrav = false; lastGyroNs = 0L; yawRateDps = 0f; recentTurnDeg = 0f
  }

  fun turnFactor(): Float {
    val byRate = abs(yawRateDps) / 16f
    val byRecent = recentTurnDeg / 20f
    return max(byRate, byRecent).coerceIn(0f, 1f)
  }

  fun isActivelyTurning(): Boolean {
    return abs(yawRateDps) >= 11f || recentTurnDeg >= 14f || (SystemClock.elapsedRealtime() - lastTurnActiveMs) < 900L
  }

  override fun onSensorChanged(ev: SensorEvent) {
    when (ev.sensor.type) {
      Sensor.TYPE_ACCELEROMETER -> {
        val ax = ev.values[0]; val ay = ev.values[1]; val az = ev.values[2]
        if (!hasGrav) {
          gx = ax; gy = ay; gz = az; hasGrav = true
        } else {
          gx += (ax - gx) * 0.06f
          gy += (ay - gy) * 0.06f
          gz += (az - gz) * 0.06f
        }
      }
      Sensor.TYPE_GYROSCOPE -> {
        val nowNs = ev.timestamp
        val prevNs = lastGyroNs
        lastGyroNs = nowNs
        if (!hasGrav || prevNs == 0L) return
        val dt = (nowNs - prevNs) * 1e-9f
        if (dt <= 0.0005f || dt > 0.25f) return

        val wx = ev.values[0]; val wy = ev.values[1]; val wz = ev.values[2]
        val wNorm = sqrt(wx * wx + wy * wy + wz * wz)
        val gNorm = sqrt(gx * gx + gy * gy + gz * gz)
        if (gNorm < 6.2f || gNorm > 13.8f) return

        // Loc bo thao tac cam lat dien thoai nhet vao tui quan (> 210 do/giay)
        if (wNorm > 3.66f) {
          yawRateDps *= 0.5f
          return
        }

        val yawRad = -(wx * gx + wy * gy + wz * gz) / gNorm
        var rawDps = Math.toDegrees(yawRad.toDouble()).toFloat()
        if (abs(rawDps) < 1.35f) rawDps = 0f

        yawRateDps = yawRateDps * 0.62f + rawDps * 0.38f
        if (abs(yawRateDps) >= 11f) lastTurnActiveMs = SystemClock.elapsedRealtime()

        if (hasHeading && abs(yawRateDps) > 0.05f) {
          fusedBrg = ((fusedBrg + yawRateDps * dt) % 360f + 360f) % 360f
        }
        val decay = exp((-dt / 1.05f).toDouble()).toFloat()
        recentTurnDeg = recentTurnDeg * decay + abs(yawRateDps) * dt
      }
    }
  }

  override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

  fun fuseGpsCourse(gpsBrg: Float, speedMps: Float, accuracyM: Float): Float {
    if (!hasHeading) {
      fusedBrg = ((gpsBrg % 360f) + 360f) % 360f
      hasHeading = true
      return fusedBrg
    }
    if (speedMps < 1.15f || accuracyM > 28f) return fusedBrg

    var err = (gpsBrg - fusedBrg) % 360f
    if (err > 180f) err -= 360f
    if (err < -180f) err += 360f

    val alpha = if (isActivelyTurning()) {
      0.06f
    } else if (abs(err) <= 22f) {
      if (speedMps >= 2.6f) 0.26f else 0.17f
    } else {
      if (accuracyM <= 11f && speedMps >= 4.0f) 0.10f else 0.035f
    }
    fusedBrg = ((fusedBrg + err * alpha) % 360f + 360f) % 360f
    return fusedBrg
  }
}

object ShopeeMapEngine {
  data class AlignedPose(val lat: Double, val lng: Double, val bearingDeg: Float)

  private val DIAC_RE = Regex("""\p{InCombiningDiacriticalMarks}+""")
  private val NON_ALNUM = Regex("""[^a-z0-9/\s]""")
  private val SP_RE = Regex("""\s+""")
  private val TARGET_RE = Regex("""(?:vào|sang|về hướng|hướng|onto|toward|towards)\s+(.+)$""", RegexOption.IGNORE_CASE)
  private val ALLEY_RE = Regex("""^(hem|ngo|ngach)\s+(\d+[a-z0-9/]*)""")

  @Volatile private var curRoadNorm: String = ""
  @Volatile private var lockedNamedLat: Double = 0.0
  @Volatile private var lockedNamedLng: Double = 0.0
  @Volatile private var gateAnchorKey: String = ""
  @Volatile private var gateAnchorLat: Double = 0.0
  @Volatile private var gateAnchorLng: Double = 0.0

  fun softAlignPose(
    rawLat: Double,
    rawLng: Double,
    imuBrg: Float,
    speedMps: Float,
    roads: List<RoadPoly>
  ): AlignedPose {
    if (rawLat == 0.0 && rawLng == 0.0) return AlignedPose(rawLat, rawLng, imuBrg)
    val tf = PocketImuEngine.turnFactor()
    if (tf >= 0.85f) return AlignedPose(rawLat, rawLng, imuBrg)

    val pool = if (roads.isNotEmpty()) roads else OfflineRoadDb.queryAround(rawLat, rawLng, 320)
    if (pool.isEmpty()) return AlignedPose(rawLat, rawLng, imuBrg)

    val cosLat = cos(Math.toRadians(rawLat)).coerceAtLeast(0.2)
    var bestLat = rawLat; var bestLng = rawLng; var bestTan = imuBrg
    var bestSc = Double.MAX_VALUE; var bestNorm = ""; var matched = false
    val stickScale = (1f - tf).toDouble()

    for (r in pool) {
      val pts = r.pts
      if (pts.size < 2) continue
      val rn = normVn(r.name)
      val sameBonus = if (curRoadNorm.isNotBlank() && rn == curRoadNorm) -7.0 * stickScale else 0.0
      for (i in 0 until pts.size - 1) {
        val pr = projWithOvershoot(rawLat, rawLng, pts[i], pts[i + 1], cosLat)
        if (pr.perpM > 9.5 || pr.overshootM > 2.2) continue
        val fb = brg(pts[i].lat, pts[i].lng, pts[i + 1].lat, pts[i + 1].lng)
        val rb = (fb + 180f) % 360f
        val df = angDiff(imuBrg, fb)
        val dr = angDiff(imuBrg, rb)
        val ma = if (df <= dr) df else dr
        if (ma > 36f) continue
        val sc = pr.perpM + ma * 0.35 + pr.overshootM * 2.0 + sameBonus
        if (sc < bestSc) {
          bestSc = sc; bestLat = pr.lat; bestLng = pr.lng
          bestTan = if (df <= dr) fb else rb; bestNorm = rn; matched = true
        }
      }
    }

    if (!matched) return AlignedPose(rawLat, rawLng, imuBrg)
    if (bestNorm.isNotBlank()) curRoadNorm = bestNorm

    val posBlend = (0.65 * (1.0 - tf)).coerceIn(0.0, 0.65)
    val outLat = rawLat + (bestLat - rawLat) * posBlend
    val outLng = rawLng + (bestLng - rawLng) * posBlend

    val outBrg = if (speedMps >= 1.6f && tf < 0.35f) {
      val d = signedDelta(imuBrg, bestTan)
      if (abs(d) <= 22f) ((imuBrg + d * 0.55f * (1f - tf / 0.35f)) + 360f) % 360f else imuBrg
    } else imuBrg

    return AlignedPose(outLat, outLng, outBrg)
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
    if (gKey != gateAnchorKey) {
      gateAnchorKey = gKey; gateAnchorLat = 0.0; gateAnchorLng = 0.0
      lockedNamedLat = 0.0; lockedNamedLng = 0.0
    }

    if (pool.isEmpty()) return buildStraightGateVec(uLat, uLng, brgDeg, if (hasTurn) effStep.coerceIn(10.0, 165.0) else 135.0, cosLat)

    var sR = -1; var sS = 0; var sFwd = true; var sPt = LatLng(uLat, uLng); var bestSc = Double.MAX_VALUE
    for (r in pool.indices) {
      val pts = pool[r].pts
      val rn = normVn(pool[r].name)
      val stick = if (curRoadNorm.isNotBlank() && rn == curRoadNorm && !PocketImuEngine.isActivelyTurning()) -10.0 else 0.0
      for (i in 0 until pts.size - 1) {
        val pr = projWithOvershoot(uLat, uLng, pts[i], pts[i + 1], cosLat)
        if (pr.perpM > 26.0 || pr.overshootM > 3.5) continue
        val fb = brg(pts[i].lat, pts[i].lng, pts[i + 1].lat, pts[i + 1].lng)
        val rb = (fb + 180f) % 360f
        val df = angDiff(brgDeg, fb)
        val dr = angDiff(brgDeg, rb)
        val ma = if (df <= dr) df else dr
        if (ma > 52f) continue
        val sc = pr.perpM + ma * 0.38 + pr.overshootM * 1.5 + stick
        if (sc < bestSc) {
          bestSc = sc; sR = r; sS = i; sFwd = df <= dr; sPt = LatLng(pr.lat, pr.lng)
        }
      }
    }

    if (sR < 0) return buildStraightGateVec(uLat, uLng, brgDeg, if (hasTurn) effStep.coerceIn(10.0, 165.0) else 135.0, cosLat)

    val sPts = pool[sR].pts
    val initBrg = if (sFwd) brg(sPts[sS].lat, sPts[sS].lng, sPts[sS + 1].lat, sPts[sS + 1].lng)
                  else brg(sPts[sS + 1].lat, sPts[sS + 1].lng, sPts[sS].lat, sPts[sS].lng)

    val maxTrace = if (hasTurn && effStep <= 195.0) (effStep + 26.0).coerceIn(18.0, 215.0) else 175.0
    val tracedPts = ArrayList<LatLng>(32).apply { add(sPt) }
    val tracedDist = ArrayList<Double>(32).apply { add(0.0) }
    val tracedBrg = ArrayList<Float>(32).apply { add(initBrg) }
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
          if (accM > 4.0 && cNorm.isBlank() && angDiff(lastB, segB) > 52f) {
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
        val maxA = if (same) 65f else 36f
        for (v in cp.indices) {
          val dn = fastM(lastP.lat, lastP.lng, cp[v].lat, cp[v].lng)
          if (dn > 14.0) continue
          for (df in listOf(true, false)) {
            val si = if (df) v + 1 else v - 1
            if (si !in cp.indices) continue
            if (fastM(cp[v].lat, cp[v].lng, cp[si].lat, cp[si].lng) < 1.0) continue
            val ang = angDiff(lastB, brg(cp[v].lat, cp[v].lng, cp[si].lat, cp[si].lng))
            if (ang > maxA) continue
            val sc = dn + ang * 0.65 + (if (same) -25.0 else 0.0)
            if (sc < bSc) { bSc = sc; nR = cand; nF = df; nI = si }
          }
        }
      }
      if (nR < 0) break
      vis.add(nR); cR = nR; cFwd = nF; cI = nI
    }

    if (hasTurn && effStep <= 190.0 && targetNorm.length >= 3 && tracedPts.size >= 2) {
      findExactNamedBranch(tracedPts, tracedDist, tracedBrg, effStep, man, targetNorm, pool)?.let { return it }
    }

    var cutM = if (hasTurn && effStep <= 175.0) effStep.coerceIn(8.0, 175.0) else 165.0
    if (hasTurn && effStep <= 175.0 && gateAnchorLat != 0.0) {
      val dAnc = fastM(sPt.lat, sPt.lng, gateAnchorLat, gateAnchorLng)
      if (dAnc in 4.0..185.0 && abs(dAnc - effStep) <= 22.0) {
        cutM = dAnc * 0.75 + effStep * 0.25
      }
    }

    val out = ArrayList<LatLng>(tracedPts.size + 2)
    var endB = initBrg; var reached = 0.0
    for (i in tracedPts.indices) {
      val d = tracedDist[i]
      if (d <= cutM || i == 0) {
        out.add(tracedPts[i]); endB = tracedBrg[i]; reached = d
      } else {
        val p0 = tracedPts[i - 1]; val p1 = tracedPts[i]
        val d0 = tracedDist[i - 1]
        val rt = ((cutM - d0) / (d - d0).coerceAtLeast(0.1)).coerceIn(0.0, 1.0)
        out.add(LatLng(p0.lat + (p1.lat - p0.lat) * rt, p0.lng + (p1.lng - p0.lng) * rt))
        endB = tracedBrg[i]; reached = cutM; break
      }
    }

    if (reached + 4.0 < cutM && out.isNotEmpty()) {
      val tip = out.last(); val rem = (cutM - reached).coerceIn(4.0, 150.0)
      val rd = Math.toRadians(endB.toDouble())
      out.add(LatLng(tip.lat + (rem * cos(rd)) / 111320.0, tip.lng + (rem * sin(rd)) / (111320.0 * cosLat)))
    }

    if (hasTurn && effStep <= 175.0 && out.isNotEmpty()) {
      gateAnchorLat = out.last().lat; gateAnchorLng = out.last().lng
    }
    return if (out.size >= 2) out else buildStraightGateVec(uLat, uLng, brgDeg, cutM, cosLat)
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
    val hasLock = lockedNamedLat != 0.0
    val minW = (targetM - 28.0).coerceAtLeast(0.0)
    val maxW = targetM + 28.0
    var bestSc = Double.MAX_VALUE; var bestK = -1; var bestBranch: List<LatLng>? = null

    for (r in pool.indices) {
      val rNorm = normVn(pool[r].name)
      if (!isExactStreetMatch(rNorm, tNorm)) continue
      val rp = pool[r].pts; if (rp.size < 2) continue

      for (k in 1 until tPts.size) {
        val dAlong = tDist[k]
        val nearLock = hasLock && fastM(tPts[k].lat, tPts[k].lng, lockedNamedLat, lockedNamedLng) <= 16.0
        if (!nearLock && (dAlong < minW || dAlong > maxW)) continue

        for (v in rp.indices) {
          val dj = fastM(tPts[k].lat, tPts[k].lng, rp[v].lat, rp[v].lng)
          if (dj > 16.0) continue
          for (df in listOf(true, false)) {
            val bt = collectPts(rp, v, df, 85.0)
            if (bt.size < 2) continue
            val lp = bt[min(2, bt.lastIndex)]
            val st = signedDelta(tBrg[k], brg(bt[0].lat, bt[0].lng, lp.lat, lp.lng))
            val ok = when (man) {
              "left", "sharp left", "slight left" -> st in -168f..-10f
              "right", "sharp right", "slight right" -> st in 10f..168f
              "uturn" -> abs(st) >= 115f
              else -> false
            }
            if (!ok) continue
            val lockB = if (hasLock && fastM(bt[0].lat, bt[0].lng, lockedNamedLat, lockedNamedLng) <= 14.0) -90.0 else 0.0
            val sc = abs(dAlong - targetM) + dj * 1.1 + lockB
            if (sc < bestSc) { bestSc = sc; bestK = k; bestBranch = bt }
          }
        }
      }
    }
    if (bestK < 1 || bestBranch == null) return null
    lockedNamedLat = bestBranch!![0].lat; lockedNamedLng = bestBranch!![0].lng
    val out = ArrayList<LatLng>(bestK + bestBranch!!.size + 1)
    for (i in 0..bestK) out.add(tPts[i])
    for (bp in bestBranch!!) {
      if (fastM(out.last().lat, out.last().lng, bp.lat, bp.lng) > 0.6) out.add(bp)
    }
    return if (out.size >= 2) out else null
  }

  private fun collectPts(pts: List<LatLng>, sIdx: Int, fwd: Boolean, maxM: Double): List<LatLng> {
    val out = ArrayList<LatLng>(14); var pv = pts[sIdx]; out.add(pv); var acc = 0.0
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
      if (pr.perpM > 38.0 || pr.overshootM > 8.0) continue
      val ad = angDiff(brgDeg, brg(pts[i].lat, pts[i].lng, pts[i + 1].lat, pts[i + 1].lng))
      if (ad > 75f) continue
      val sc = pr.perpM + ad * 0.30
      if (sc < bSc) { bSc = sc; bI = i; bPt = LatLng(pr.lat, pr.lng) }
    }
    if (bI < 0) return null
    val sl = ArrayList<LatLng>(36).apply { add(bPt) }
    var acc = 0.0; var pv = bPt
    for (k in (bI + 1) until pts.size) {
      val d = fastM(pv.lat, pv.lng, pts[k].lat, pts[k].lng)
      if (d > 0.5) {
        sl.add(pts[k]); acc += d; pv = pts[k]
        if (acc >= 210.0) break
      }
    }
    return if (sl.size >= 2) sl else null
  }

  private fun buildStraightGateVec(uLat: Double, uLng: Double, brgDeg: Float, lenM: Double, cosLat: Double): List<LatLng> {
    val rd = Math.toRadians(brgDeg.toDouble())
    val d = lenM.coerceIn(10.0, 165.0)
    return listOf(
      LatLng(uLat, uLng),
      LatLng(uLat + (d * cos(rd)) / 111320.0, uLng + (d * sin(rd)) / (111320.0 * cosLat))
    )
  }

  fun sliceAlleysForGlasses(uLat: Double, uLng: Double, pool: List<RoadPoly>): List<RoadPoly> {
    if (pool.isEmpty()) return emptyList()
    val cosLat = cos(Math.toRadians(uLat)).coerceAtLeast(0.2)
    val near = ArrayList<Pair<Double, RoadPoly>>(64)
    for (r in pool) {
      if (r.pts.size < 2) continue
      var minD = Double.MAX_VALUE
      for (i in 0 until r.pts.size - 1) {
        val pr = projWithOvershoot(uLat, uLng, r.pts[i], r.pts[i + 1], cosLat)
        if (pr.perpM < minD) minD = pr.perpM
      }
      if (minD <= 235.0) {
        near.add(Pair(minD + (if (r.name.isNotBlank()) -6.0 else 0.0), r))
      }
    }
    return near.sortedBy { it.first }.take(38).map { it.second }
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
    val raw = m.groupValues.getOrNull(1).orEmpty().substringBefore("(").substringBefore("•").trim()
    return normVn(raw)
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

object ZigZagBenchTest {
  private data class SimNode(val lat: Double, val lng: Double, val spdKmh: Int, val inst: String, val man: String, val distToTurnM: Double)

  @Volatile var isRunning = false; private set
  private var tickRunnable: Runnable? = null
  private var activeHandler: Handler? = null

  fun start(bt: BtClient, handler: Handler, onStatus: (String) -> Unit) {
    stop()
    isRunning = true
    activeHandler = handler
    val baseLat = 10.83550
    val baseLng = 106.64460
    val cosL = cos(Math.toRadians(baseLat))
    fun pt(eastM: Double, northM: Double) = LatLng(baseLat + northM / 111320.0, baseLng + eastM / (111320.0 * cosL))

    val waypoints = listOf(
      pt(0.0, 0.0),
      pt(0.0, 65.0),
      pt(24.0, 65.0),
      pt(24.0, 87.0),
      pt(44.0, 73.0)
    )
    val turnMeta = listOf(
      Triple("Rẽ phải vào hẻm giao hàng", "right", 1),
      Triple("Rẽ trái liên tiếp ngách 2", "left", 2),
      Triple("Rẽ gấp phải vào hẻm cụt", "sharp right", 3),
      Triple("Đã tới điểm giao Shopee", "straight", 4)
    )

    val frames = ArrayList<SimNode>(160)
    for (seg in 0 until waypoints.size - 1) {
      val a = waypoints[seg]; val b = waypoints[seg + 1]
      val segLen = ShopeeMapEngine.fastM(a.lat, a.lng, b.lat, b.lng)
      val meta = turnMeta[seg]
      var d = 0.0
      while (d < segLen) {
        val rem = (segLen - d).coerceAtLeast(0.0)
        val spdKmh = if (rem < 9.0 || d < 5.0) 7 else 28
        val stepM = (spdKmh / 3.6) * 0.20
        val r = (d / segLen).coerceIn(0.0, 1.0)
        frames.add(SimNode(a.lat + (b.lat - a.lat) * r, a.lng + (b.lng - a.lng) * r, spdKmh, meta.first, meta.second, rem))
        d += stepM
      }
    }

    val pool = OfflineRoadDb.queryAround(baseLat, baseLng, 450)
    if (pool.isNotEmpty()) {
      val sliced = ShopeeMapEngine.sliceAlleysForGlasses(baseLat, baseLng, pool)
      val waysArr = JSONArray()
      for (r in sliced) {
        val pa = JSONArray()
        for (p in r.pts) { pa.put(p.lat); pa.put(p.lng) }
        waysArr.put(JSONObject().put("n", r.name).put("p", pa))
      }
      bt.send(JSONObject().put("type", "map").put("ways", waysArr))
    }

    var idx = 0
    var curBrg = 0f
    val r = object : Runnable {
      override fun run() {
        if (!isRunning) return
        val f = frames[idx]
        val nxt = frames[(idx + 1) % frames.size]
        val rawTargetBrg = if (idx + 1 < frames.size) ShopeeMapEngine.brg(f.lat, f.lng, nxt.lat, nxt.lng) else curBrg
        val delta = ShopeeMapEngine.signedDelta(curBrg, rawTargetBrg)
        curBrg = if (idx == 0) rawTargetBrg else ((curBrg + delta * 0.55f) + 360f) % 360f

        GraphRouteMatcher.latestInstructionHint = ""
        GraphRouteMatcher.activeFullRoutePoints = emptyList()
        val guidePts = ShopeeMapEngine.buildShopeeGuidancePath(f.lat, f.lng, curBrg, f.distToTurnM, f.man, pool)
        val ptsArr = JSONArray()
        for (gp in guidePts) { ptsArr.put(gp.lat); ptsArr.put(gp.lng) }

        val navJson = JSONObject()
          .put("type", "nav")
          .put("spd", f.spdKmh)
          .put("eta", "Test ZigZag")
          .put("rem", ((frames.size - idx) * 1.1))
          .put("dist", f.distToTurnM)
          .put("inst", f.inst)
          .put("road", "Test Hẻm Shopee v6.0")
          .put("man", f.man)
          .put("lat", f.lat)
          .put("lng", f.lng)
          .put("brg", curBrg.toDouble())
          .put("pts", ptsArr)
        bt.send(navJson)
        onStatus("[Test v6.0] ${f.inst} (${f.distToTurnM.toInt()}m) • ${f.spdKmh} km/h")

        idx = (idx + 1) % frames.size
        handler.postDelayed(this, 200L)
      }
    }
    tickRunnable = r
    handler.post(r)
  }

  fun stop() {
    isRunning = false
    tickRunnable?.let { activeHandler?.removeCallbacks(it) }
    tickRunnable = null
  }
}
// === HET FILE V6.0 SHOPEE PHONE ===
