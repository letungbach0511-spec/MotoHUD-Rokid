package com.motohud.phone

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

object OfflineRoadDb {

  @Volatile
  var appContext: Context? = null

  private val loadLock = Any()
  private val initExec = Executors.newSingleThreadExecutor()

  @Volatile private var initialized = false
  @Volatile private var loadFailed = false
  @Volatile private var mappedBuf: MappedByteBuffer? = null
  @Volatile private var namesTable: Array<String> = emptyArray()

  private var originLatE6 = 0
  private var originLonE6 = 0
  private var cellDegE6 = 10_000
  private var nRows = 0
  private var nCols = 0
  private var gridIndexOffset = 0

  fun initAsync(ctx: Context) {
    appContext = ctx.applicationContext
    if (!initialized && !loadFailed) {
      initExec.execute { ensureLoaded(appContext) }
    }
  }

  private fun ensureLoaded(ctx: Context?): Boolean {
    if (initialized) return true
    if (loadFailed || ctx == null) return false
    synchronized(loadLock) {
      if (initialized) return true
      if (loadFailed) return false
      return try {
        // Xoa ban dem v53 cu (thieu hem nho) de bung ban v55 day du hem
        val oldF = File(ctx.filesDir, "hcm_region_roads_v53.bin")
        if (oldF.exists()) {
          try { oldF.delete() } catch (_: Exception) {}
        }
        val outF = File(ctx.filesDir, "hcm_region_roads_v55.bin")
        if (!outF.exists() || outF.length() < 4096L) {
          val tmpF = File(ctx.filesDir, "hcm_region_roads_v55.tmp")
          ctx.assets.open("hcm_region_roads.bin").use { inp ->
            FileOutputStream(tmpF).use { out ->
              val buf = ByteArray(131072)
              while (true) {
                val r = inp.read(buf)
                if (r <= 0) break
                out.write(buf, 0, r)
              }
              out.flush()
            }
          }
          if (outF.exists()) outF.delete()
          tmpF.renameTo(outF)
        }

        val mb = RandomAccessFile(outF, "r").use { raf ->
          raf.channel.use { ch -> ch.map(FileChannel.MapMode.READ_ONLY, 0L, ch.size()) }
        }
        mb.order(ByteOrder.BIG_ENDIAN)
        if (mb.getInt(0) != 0x4D524431) {
          loadFailed = true
          return false
        }

        originLatE6 = mb.getInt(4)
        originLonE6 = mb.getInt(8)
        cellDegE6 = mb.getInt(12).coerceAtLeast(1000)
        nRows = mb.getInt(16)
        nCols = mb.getInt(20)
        val strOff = mb.getInt(24)
        gridIndexOffset = mb.getInt(32)

        val sb = mb.duplicate().apply {
          order(ByteOrder.BIG_ENDIAN)
          position(strOff)
        }
        val numStrs = sb.int
        val arr = Array(numStrs) { "" }
        var scratch = ByteArray(256)
        for (i in 0 until numStrs) {
          val sl = sb.short.toInt() and 0xFFFF
          if (sl > 0) {
            if (sl > scratch.size) scratch = ByteArray(sl)
            sb.get(scratch, 0, sl)
            arr[i] = String(scratch, 0, sl, Charsets.UTF_8)
          }
        }

        namesTable = arr
        mappedBuf = mb
        initialized = true
        true
      } catch (_: Exception) {
        loadFailed = true
        false
      }
    }
  }

  private data class ScoredWay(val poly: RoadPoly, val minD: Double, val prio: Int)

  fun queryAround(centerLat: Double, centerLng: Double, radiusMeters: Int = 850): List<RoadPoly> {
    if (!ensureLoaded(appContext)) return emptyList()
    val baseBuf = mappedBuf ?: return emptyList()

    val latE6 = (centerLat * 1e6).toInt()
    val lonE6 = (centerLng * 1e6).toInt()
    if (latE6 < originLatE6 + 10_000 || latE6 >= originLatE6 + nRows * cellDegE6 - 10_000 ||
      lonE6 < originLonE6 + 10_000 || lonE6 >= originLonE6 + nCols * cellDegE6 - 10_000
    ) {
      return emptyList()
    }

    val buf = baseBuf.duplicate().apply { order(ByteOrder.BIG_ENDIAN) }
    val strArr = namesTable
    val cr = (latE6 - originLatE6) / cellDegE6
    val cc = (lonE6 - originLonE6) / cellDegE6
    val span = max(1, (radiusMeters / 950) + 1)
    val cosLat = cos(Math.toRadians(centerLat)).coerceAtLeast(0.2)
    val radD = radiusMeters.toDouble()
    val seen = HashSet<Int>(1024)
    val cands = ArrayList<ScoredWay>(640)

    for (r in max(0, cr - span)..min(nRows - 1, cr + span)) {
      val rowBase = r * nCols
      for (c in max(0, cc - span)..min(nCols - 1, cc + span)) {
        val hOff = gridIndexOffset + (rowBase + c) * 8
        val listOff = buf.getInt(hOff)
        val cnt = buf.getInt(hOff + 4)

        for (k in 0 until cnt) {
          val wOff = buf.getInt(listOff + k * 4)
          if (!seen.add(wOff)) continue

          val prio = buf.get(wOff).toInt() and 0xFF
          val nPts = buf.get(wOff + 1).toInt() and 0xFF
          if (nPts < 2) continue
          val nameId = buf.getInt(wOff + 2)
          var cla = buf.getInt(wOff + 6)
          var clo = buf.getInt(wOff + 10)

          val pts = ArrayList<LatLng>(nPts)
          var pla = cla * 1e-6
          var plo = clo * 1e-6
          pts.add(LatLng(pla, plo))

          var minD = hypot((plo - centerLng) * 111320.0 * cosLat, (pla - centerLat) * 111320.0)
          var pPos = wOff + 14
          for (pIdx in 1 until nPts) {
            cla += buf.getShort(pPos).toInt()
            clo += buf.getShort(pPos + 2).toInt()
            pPos += 4
            val la = cla * 1e-6
            val lo = clo * 1e-6
            pts.add(LatLng(la, lo))
            val sd = segDistM(centerLat, centerLng, pla, plo, la, lo, cosLat)
            if (sd < minD) minD = sd
            pla = la
            plo = lo
          }

          if (minD <= radD) {
            val nm = if (nameId in strArr.indices) strArr[nameId] else ""
            cands.add(ScoredWay(RoadPoly(nm, pts), minD, prio))
          }
        }
      }
    }

    // Uu tien tuyet doi MOI con hem/duong trong ban kinh 300m quanh xe (khong bao gio mat hem khong ten!)
    return cands
      .sortedBy {
        if (it.minD <= 300.0) it.minD
        else 1000.0 + it.prio * 3000.0 + it.minD
      }
      .take(450)
      .map { it.poly }
  }

  fun segDistM(
    uLat: Double,
    uLng: Double,
    aLat: Double,
    aLng: Double,
    bLat: Double,
    bLng: Double,
    cosLat: Double
  ): Double {
    val ax = (aLng - uLng) * 111320.0 * cosLat
    val ay = (aLat - uLat) * 111320.0
    val vx = (bLng - uLng) * 111320.0 * cosLat - ax
    val vy = (bLat - uLat) * 111320.0 - ay
    val l2 = vx * vx + vy * vy
    val t = if (l2 > 0.01) ((-ax * vx - ay * vy) / l2).coerceIn(0.0, 1.0) else 0.0
    return hypot(ax + t * vx, ay + t * vy)
  }
}

object FastOverpassLoader {

  private val MIRRORS = listOf(
    "https://overpass.kumi.systems/api/interpreter",
    "https://lz4.overpass-api.de/api/interpreter",
    "https://maps.mail.ru/osm/tools/overpass/api/interpreter",
    "https://overpass.private.coffee/api/interpreter"
  )

  private val EXCLUDED = setOf(
    "steps", "cycleway", "corridor", "bridleway",
    "proposed", "construction", "platform", "track"
  )

  private val pool = Executors.newCachedThreadPool()
  @Volatile private var cLat = 0.0
  @Volatile private var cLng = 0.0
  @Volatile private var cRoads: List<RoadPoly> = emptyList()

  fun fetchPool(centerLat: Double, centerLng: Double, requestedRadius: Int = 850): List<RoadPoly> {
    val rad = maxOf(requestedRadius, 850)
    val off = OfflineRoadDb.queryAround(centerLat, centerLng, rad)
    if (off.isNotEmpty()) {
      cLat = centerLat
      cLng = centerLng
      cRoads = off
      return off
    }
    if (cRoads.isNotEmpty() && fastM(cLat, cLng, centerLat, centerLng) < 280.0) {
      return cRoads
    }

    val latS = String.format(Locale.US, "%.5f", centerLat)
    val lngS = String.format(Locale.US, "%.5f", centerLng)
    val q = """[out:json][timeout:6];way["highway"](around:$rad,$latS,$lngS);out geom qt;"""
    val body = "data=" + URLEncoder.encode(q, "UTF-8")
    val win = AtomicReference<List<RoadPoly>?>(null)
    val latch = CountDownLatch(1)
    val done = AtomicInteger(0)

    for (ep in MIRRORS.take(3)) {
      pool.execute {
        try {
          val r = queryMirror(ep, body, centerLat, centerLng)
          if (r.isNotEmpty() && win.compareAndSet(null, r)) latch.countDown()
        } catch (_: Exception) {
        } finally {
          if (done.incrementAndGet() >= 3) latch.countDown()
        }
      }
    }
    try { latch.await(6200L, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) {}

    var res = win.get()
    if (res.isNullOrEmpty()) {
      res = try { queryMirror(MIRRORS.last(), body, centerLat, centerLng) } catch (_: Exception) { null }
    }
    if (!res.isNullOrEmpty()) {
      cLat = centerLat
      cLng = centerLng
      cRoads = res
      return res
    }
    return cRoads
  }

  private fun queryMirror(ep: String, body: String, cLa: Double, cLo: Double): List<RoadPoly> {
    val conn = (URL(ep).openConnection() as HttpURLConnection).apply {
      requestMethod = "POST"
      doOutput = true
      connectTimeout = 3500
      readTimeout = 5500
      setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
      setRequestProperty("User-Agent", "MotoHUD-Rokid-VN/5.5")
    }
    return try {
      conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
      if (conn.responseCode !in 200..299) return emptyList()
      val els = JSONObject(conn.inputStream.bufferedReader().readText()).optJSONArray("elements") ?: return emptyList()
      val list = ArrayList<Pair<Double, RoadPoly>>(els.length())
      for (i in 0 until els.length()) {
        val el = els.optJSONObject(i) ?: continue
        val tags = el.optJSONObject("tags")
        val hw = tags?.optString("highway", "").orEmpty()
        if (hw.isBlank() || hw in EXCLUDED) continue
        if (tags?.optString("indoor") == "yes") continue
        val fwType = tags?.optString("footway", "").orEmpty()
        if (fwType == "sidewalk" || fwType == "crossing") continue
        if (tags?.optString("motorcycle") == "no" || tags?.optString("motor_vehicle") == "no") continue

        val gm = el.optJSONArray("geometry") ?: continue
        if (gm.length() < 2) continue
        val nm = tags?.optString("name", "").orEmpty()
        val pts = ArrayList<LatLng>(gm.length())
        var minD = Double.MAX_VALUE
        for (j in 0 until gm.length()) {
          val g = gm.getJSONObject(j)
          val la = g.getDouble("lat")
          val lo = g.getDouble("lon")
          pts.add(LatLng(la, lo))
          val d = fastM(cLa, cLo, la, lo)
          if (d < minD) minD = d
        }
        val score = if (minD <= 300.0) minD else {
          val prio = if (hw.startsWith("trunk") || hw.startsWith("primary") || hw.startsWith("secondary")) 0 else if (nm.isNotBlank()) 1 else 2
          1000.0 + prio * 3000.0 + minD
        }
        list.add(Pair(score, RoadPoly(nm, pts)))
      }
      list.sortedBy { it.first }.take(380).map { it.second }
    } finally {
      conn.disconnect()
    }
  }

  fun sliceForGlasses(uLat: Double, uLng: Double, pool: List<RoadPoly>): List<RoadPoly> {
    if (pool.isEmpty()) return emptyList()
    val cosLat = cos(Math.toRadians(uLat)).coerceAtLeast(0.2)
    val near = ArrayList<Pair<Double, RoadPoly>>(72)
    for (r in pool) {
      if (r.pts.size < 2) continue
      var minD = Double.MAX_VALUE
      for (i in 0 until r.pts.size - 1) {
        val d = OfflineRoadDb.segDistM(uLat, uLng, r.pts[i].lat, r.pts[i].lng, r.pts[i + 1].lat, r.pts[i + 1].lng, cosLat)
        if (d < minD) minD = d
      }
      if (minD <= 280.0) {
        near.add(Pair(minD + (if (r.name.isNotBlank()) -10.0 else 0.0), r))
      }
    }
    return near.sortedBy { it.first }.take(56).map { it.second }
  }

  private fun fastM(a1: Double, o1: Double, a2: Double, o2: Double): Double {
    val dy = (a2 - a1) * 111320.0
    val dx = (o2 - o1) * 111320.0 * cos(Math.toRadians((a1 + a2) * 0.5))
    return sqrt(dx * dx + dy * dy)
  }
}

object GraphRouteMatcher {

  data class SnappedCamera(val lat: Double, val lng: Double, val bearingDeg: Float)

  @Volatile var latestInstructionHint: String = ""
  @Volatile var activeFullRoutePoints: List<LatLng> = emptyList()

  // Bo nho quan tinh (Hysteresis) chong nhay huong & chong nhay nhanh hem
  @Volatile private var filteredBrg: Float = Float.NaN
  @Volatile private var pendingSpikeDir: Int = 0
  @Volatile private var lockedRoadNorm: String = ""
  @Volatile private var lockedRoadBrg: Float = Float.NaN
  @Volatile private var lockedSnapLat: Double = 0.0
  @Volatile private var lockedSnapLng: Double = 0.0

  @Volatile private var lockedBranchKey: String = ""
  @Volatile private var lockedBranchLat: Double = 0.0
  @Volatile private var lockedBranchLng: Double = 0.0
  @Volatile private var lockedStubAnchorLat: Double = 0.0
  @Volatile private var lockedStubAnchorLng: Double = 0.0

  private val DIAC_RE = Regex("""\p{InCombiningDiacriticalMarks}+""")
  private val NON_ALNUM = Regex("""[^a-z0-9/\s]""")
  private val SP_RE = Regex("""\s+""")
  private val TARGET_RE = Regex("""(?:vào|sang|về hướng|hướng|onto|toward|towards)\s+(.+)$""", RegexOption.IGNORE_CASE)
  private val ALLEY_RE = Regex("""^(hem|ngo|ngach)\s+(\d+[a-z0-9/]*)""")

  fun filterGpsBearing(rawBrg: Float, speedMps: Float): Float {
    if (filteredBrg.isNaN()) {
      filteredBrg = rawBrg
      return rawBrg
    }
    val d = signedDelta(filteredBrg, rawBrg)
    val ad = abs(d)
    if (ad < 2.0f) return filteredBrg

    val alpha: Float
    if (ad >= 20f) {
      val dir = if (d > 0f) 1 else -1
      if (dir == pendingSpikeDir) {
        // Mau GPS thu 2 lien tiep xac nhan xe dang om cua that
        alpha = if (speedMps >= 2.5f) 0.60f else 0.44f
      } else {
        // Mau dot bien dau tien (nhieu doi tuong trong hem) -> kich loc manh
        pendingSpikeDir = dir
        alpha = 0.18f
      }
    } else {
      pendingSpikeDir = 0
      alpha = 0.26f
    }
    filteredBrg = ((filteredBrg + d * alpha) + 360f) % 360f
    return filteredBrg
  }

  fun snapCameraToRoad(
    rawLat: Double,
    rawLng: Double,
    rawBrg: Float,
    speedMps: Float,
    roads: List<RoadPoly>
  ): SnappedCamera {
    if (rawLat == 0.0 && rawLng == 0.0) return SnappedCamera(rawLat, rawLng, rawBrg)
    val cosLat = cos(Math.toRadians(rawLat)).coerceAtLeast(0.2)
    val pool = if (roads.isNotEmpty()) roads else OfflineRoadDb.queryAround(rawLat, rawLng, 350)
    if (pool.isEmpty()) return SnappedCamera(rawLat, rawLng, rawBrg)

    val ix = getIdx(pool)
    var bestLat = rawLat
    var bestLng = rawLng
    var bestTan = rawBrg
    var bestSc = Double.MAX_VALUE
    var matched = false

    for (r in pool.indices) {
      val pts = pool[r].pts
      val rNorm = ix.norms[r]
      val sameLocked = lockedRoadNorm.isNotBlank() && rNorm == lockedRoadNorm
      for (i in 0 until pts.size - 1) {
        val (qp, qd) = projSeg(rawLat, rawLng, pts[i], pts[i + 1], cosLat)
        if (qd > 20.0) continue
        val fb = brg(pts[i].lat, pts[i].lng, pts[i + 1].lat, pts[i + 1].lng)
        val rb = (fb + 180f) % 360f
        val df: Float = angDiff(rawBrg, fb)
        val dr: Float = angDiff(rawBrg, rb)
        val ma: Float = if (df <= dr) df else dr
        if (ma > 50f) continue
        val segTan = if (df <= dr) fb else rb

        val nameBonus = if (sameLocked) -14.0 else 0.0
        val brgBonus = if (!lockedRoadBrg.isNaN() && angDiff(segTan, lockedRoadBrg) <= 22f) -12.0 else 0.0
        val contBonus = if (lockedSnapLat != 0.0 && fastM(qp.lat, qp.lng, lockedSnapLat, lockedSnapLng) <= 18.0) -8.0 else 0.0
        val sc = qd + ma * 0.36 + nameBonus + brgBonus + contBonus

        if (sc < bestSc) {
          bestSc = sc
          bestLat = qp.lat
          bestLng = qp.lng
          bestTan = segTan
          matched = true
        }
      }
    }
    if (!matched) return SnappedCamera(rawLat, rawLng, rawBrg)

    val lockedBrg = if (speedMps >= 1.5f) {
      val d: Float = signedDelta(rawBrg, bestTan)
      if (abs(d) <= 38f) ((rawBrg + d * 0.86f) + 360f) % 360f else rawBrg
    } else if (!lockedRoadBrg.isNaN() && angDiff(bestTan, lockedRoadBrg) <= 28f) {
      bestTan
    } else {
      rawBrg
    }
    return SnappedCamera(bestLat, bestLng, lockedBrg)
  }

  private class Idx(
    val ref: List<RoadPoly>,
    val norms: Array<String>,
    val mnLa: DoubleArray,
    val mxLa: DoubleArray,
    val mnLo: DoubleArray,
    val mxLo: DoubleArray
  )

  @Volatile private var cachedIdx: Idx? = null

  private fun getIdx(roads: List<RoadPoly>): Idx {
    val cur = cachedIdx
    if (cur != null && cur.ref === roads) return cur
    val n = roads.size
    val norms = Array(n) { "" }
    val mnLa = DoubleArray(n)
    val mxLa = DoubleArray(n)
    val mnLo = DoubleArray(n)
    val mxLo = DoubleArray(n)
    for (i in 0 until n) {
      norms[i] = normVn(roads[i].name)
      var a0 = 999.0; var a1 = -999.0; var o0 = 999.0; var o1 = -999.0
      for (p in roads[i].pts) {
        if (p.lat < a0) a0 = p.lat
        if (p.lat > a1) a1 = p.lat
        if (p.lng < o0) o0 = p.lng
        if (p.lng > o1) o1 = p.lng
      }
      mnLa[i] = a0; mxLa[i] = a1; mnLo[i] = o0; mxLo[i] = o1
    }
    return Idx(roads, norms, mnLa, mxLa, mnLo, mxLo).also { cachedIdx = it }
  }

  private data class TV(val pt: LatLng, val dM: Double, val brg: Float, val rIdx: Int)

  fun buildGuidancePath(
    uLat: Double,
    uLng: Double,
    brgDeg: Float,
    stepDistM: Double,
    man: String,
    roads: List<RoadPoly>
  ): List<LatLng> {
    trySliceFull(uLat, uLng, brgDeg)?.let { if (it.size >= 2) return it }
    val cosLat = cos(Math.toRadians(uLat)).coerceAtLeast(0.2)
    val pool = if (roads.isNotEmpty()) roads else OfflineRoadDb.queryAround(uLat, uLng, 850)
    if (pool.isEmpty()) return fallbackVec(uLat, uLng, brgDeg, stepDistM, man, cosLat)

    val ix = getIdx(pool)
    val targetNorm = extractTarget(latestInstructionHint)
    val bKey = "$man|$targetNorm"
    if (bKey != lockedBranchKey) {
      lockedBranchKey = bKey
      lockedBranchLat = 0.0; lockedBranchLng = 0.0
      lockedStubAnchorLat = 0.0; lockedStubAnchorLng = 0.0
    }

    val hasTurn = man in setOf("left", "sharp left", "slight left", "right", "sharp right", "slight right", "uturn")
    val effStep = if (stepDistM > 3.0) stepDistM else 45.0
    val maxMain = if (hasTurn && effStep <= 210.0) effStep.coerceIn(14.0, 210.0) else 195.0
    val sLa = 45.0 / 111320.0
    val sLo = 45.0 / (111320.0 * cosLat)

    var sR = -1; var sS = 0; var sFwd = true; var sPt = LatLng(uLat, uLng); var bestSc = Double.MAX_VALUE
    for (r in pool.indices) {
      if (uLat < ix.mnLa[r] - sLa || uLat > ix.mxLa[r] + sLa || uLng < ix.mnLo[r] - sLo || uLng > ix.mxLo[r] + sLo) continue
      val pts = pool[r].pts
      val sameRoad = lockedRoadNorm.isNotBlank() && ix.norms[r] == lockedRoadNorm
      for (i in 0 until pts.size - 1) {
        val (qPt, qD) = projSeg(uLat, uLng, pts[i], pts[i + 1], cosLat)
        if (qD > 38.0) continue
        val fb = brg(pts[i].lat, pts[i].lng, pts[i + 1].lat, pts[i + 1].lng)
        val rb = (fb + 180f) % 360f
        val df = angDiff(brgDeg, fb)
        val dr = angDiff(brgDeg, rb)
        val ma = if (df <= dr) df else dr
        if (ma > 62f) continue
        val segB = if (df <= dr) fb else rb

        val roadStick = if (sameRoad) -22.0 else 0.0
        val brgStick = if (!lockedRoadBrg.isNaN() && angDiff(segB, lockedRoadBrg) <= 22f) -16.0 else 0.0
        val posStick = if (lockedSnapLat != 0.0 && fastM(qPt.lat, qPt.lng, lockedSnapLat, lockedSnapLng) <= 18.0) -10.0 else 0.0
        val sc = qD + ma * 0.40 + roadStick + brgStick + posStick
        if (sc < bestSc) {
          bestSc = sc; sR = r; sS = i; sFwd = df <= dr; sPt = qPt
        }
      }
    }
    if (sR < 0) return fallbackVec(uLat, uLng, brgDeg, effStep, man, cosLat)

    val sPts = pool[sR].pts
    val initBrg = if (sFwd) brg(sPts[sS].lat, sPts[sS].lng, sPts[sS + 1].lat, sPts[sS + 1].lng)
    else brg(sPts[sS + 1].lat, sPts[sS + 1].lng, sPts[sS].lat, sPts[sS].lng)
    lockedRoadNorm = ix.norms[sR]
    lockedRoadBrg = initBrg
    lockedSnapLat = sPt.lat
    lockedSnapLng = sPt.lng

    val backTarget = if (sFwd) sPts[sS] else sPts[sS + 1]
    val bd = fastM(sPt.lat, sPt.lng, backTarget.lat, backTarget.lng)
    val backPt = when {
      bd < 1.5 -> null
      bd <= 24.0 -> backTarget
      else -> {
        val rr = 24.0 / bd
        LatLng(sPt.lat + (backTarget.lat - sPt.lat) * rr, sPt.lng + (backTarget.lng - sPt.lng) * rr)
      }
    }

    val traced = ArrayList<TV>(40).apply { add(TV(sPt, 0.0, initBrg, sR)) }
    val vis = HashSet<Int>().apply { add(sR) }
    val limM = if (hasTurn && effStep <= 210.0) (maxMain + 32.0).coerceAtMost(235.0) else 195.0
    val jLa = 22.0 / 111320.0
    val jLo = 22.0 / (111320.0 * cosLat)
    var cR = sR; var cFwd = sFwd; var cI = if (sFwd) sS + 1 else sS
    var accM = 0.0; var lastP = sPt; var lastB = initBrg

    while (accM < limM) {
      val cPts = pool[cR].pts
      val cNorm = ix.norms[cR]
      while (if (cFwd) cI < cPts.size else cI >= 0) {
        val np = cPts[cI]
        val sd = fastM(lastP.lat, lastP.lng, np.lat, np.lng)
        if (sd > 0.4) {
          lastB = brg(lastP.lat, lastP.lng, np.lat, np.lng)
          if (accM + sd >= limM) {
            val rt = ((limM - accM) / sd).coerceIn(0.0, 1.0)
            lastP = LatLng(lastP.lat + (np.lat - lastP.lat) * rt, lastP.lng + (np.lng - lastP.lng) * rt)
            accM = limM
            traced.add(TV(lastP, accM, lastB, cR))
            break
          }
          accM += sd; lastP = np; traced.add(TV(np, accM, lastB, cR))
        }
        cI += if (cFwd) 1 else -1
      }
      if (accM >= limM) break

      var nR = -1; var nF = true; var nI = 0; var bSc = Double.MAX_VALUE
      for (cand in pool.indices) {
        if (cand in vis) continue
        if (lastP.lat < ix.mnLa[cand] - jLa || lastP.lat > ix.mxLa[cand] + jLa ||
          lastP.lng < ix.mnLo[cand] - jLo || lastP.lng > ix.mxLo[cand] + jLo) continue
        val cp = pool[cand].pts
        if (cp.size < 2) continue
        val same = cNorm.isNotBlank() && cNorm == ix.norms[cand]
        val maxA = if (same) 78f else 46f
        for (v in cp.indices) {
          val dn = fastM(lastP.lat, lastP.lng, cp[v].lat, cp[v].lng)
          if (dn > 18.0) continue
          for (df in listOf(true, false)) {
            val si = if (df) v + 1 else v - 1
            if (si !in cp.indices) continue
            if (fastM(cp[v].lat, cp[v].lng, cp[si].lat, cp[si].lng) < 1.0) continue
            val ang = angDiff(lastB, brg(cp[v].lat, cp[v].lng, cp[si].lat, cp[si].lng))
            if (ang > maxA) continue
            val sc = dn + ang * 0.62 + (if (same) -28.0 else 0.0)
            if (sc < bSc) {
              bSc = sc; nR = cand; nF = df; nI = si
            }
          }
        }
      }
      if (nR < 0) break
      vis.add(nR); cR = nR; cFwd = nF; cI = nI
    }

    if (hasTurn && effStep <= 205.0 && traced.size >= 2) {
      findBranch(traced, maxMain, man, targetNorm, pool, ix, cosLat)?.let { (cutIdx, bPts) ->
        lockedBranchLat = bPts[0].lat
        lockedBranchLng = bPts[0].lng
        val out = ArrayList<LatLng>(traced.size + bPts.size + 2)
        if (backPt != null) out.add(backPt)
        for (k in 0..cutIdx) addDist(out, traced[k].pt)
        for (bp in bPts) addDist(out, bp)
        if (out.size >= 2) return out
      }
    }

    // Neu co lenh re nhung chua khop nhanh OSM, ghim co dinh diem re trong toa do the gioi de khong giat!
    var cutTargetM = maxMain
    if (hasTurn && effStep <= 175.0) {
      if (lockedStubAnchorLat != 0.0) {
        val dAnc = fastM(sPt.lat, sPt.lng, lockedStubAnchorLat, lockedStubAnchorLng)
        if (dAnc in 4.0..200.0 && abs(dAnc - effStep) <= 32.0) {
          cutTargetM = dAnc
        } else {
          lockedStubAnchorLat = 0.0; lockedStubAnchorLng = 0.0
        }
      }
    }

    val out = ArrayList<LatLng>(traced.size + 4)
    if (backPt != null) out.add(backPt)
    var endB = initBrg; var reached = 0.0
    for (i in traced.indices) {
      val tv = traced[i]
      if (tv.dM <= cutTargetM || i == 0) {
        addDist(out, tv.pt); endB = tv.brg; reached = tv.dM
      } else {
        val pv = traced[i - 1]
        val rt = ((cutTargetM - pv.dM) / (tv.dM - pv.dM).coerceAtLeast(0.1)).coerceIn(0.0, 1.0)
        addDist(out, LatLng(pv.pt.lat + (tv.pt.lat - pv.pt.lat) * rt, pv.pt.lng + (tv.pt.lng - pv.pt.lng) * rt))
        endB = tv.brg; reached = cutTargetM; break
      }
    }
    if (reached + 6.0 < cutTargetM && out.isNotEmpty()) {
      val tip = out.last()
      val rem = (cutTargetM - reached).coerceIn(15.0, 175.0)
      val rd = Math.toRadians(endB.toDouble())
      addDist(out, LatLng(tip.lat + (rem * cos(rd)) / 111320.0, tip.lng + (rem * sin(rd)) / (111320.0 * cosLat)))
    }
    if (hasTurn && effStep <= 175.0 && out.size >= 2) {
      val tip = out.last()
      if (lockedStubAnchorLat == 0.0) {
        lockedStubAnchorLat = tip.lat
        lockedStubAnchorLng = tip.lng
      }
      val td = idealAngle(man)
      if (td != 0f) {
        val tr = Math.toRadians(((endB + td + 360f) % 360f).toDouble())
        addDist(out, LatLng(tip.lat + (48.0 * cos(tr)) / 111320.0, tip.lng + (48.0 * sin(tr)) / (111320.0 * cosLat)))
      }
    }
    return if (out.size >= 2) out else fallbackVec(uLat, uLng, brgDeg, effStep, man, cosLat)
  }

  private fun findBranch(
    traced: List<TV>,
    targetM: Double,
    man: String,
    tNorm: String,
    pool: List<RoadPoly>,
    ix: Idx,
    cosLat: Double
  ): Pair<Int, List<LatLng>>? {
    val hasLock = lockedBranchLat != 0.0 || lockedBranchLng != 0.0
    val minW = (targetM - 22.0).coerceAtLeast(0.0)
    val maxW = targetM + 24.0
    val ideal = idealAngle(man)
    val pLa = 
