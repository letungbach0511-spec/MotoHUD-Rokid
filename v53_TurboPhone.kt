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
                val outF = File(ctx.filesDir, "hcm_region_roads_v53.bin")
                if (!outF.exists() || outF.length() < 4096L) {
                    val tmpF = File(ctx.filesDir, "hcm_region_roads_v53.tmp")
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
        val cands = ArrayList<ScoredWay>(512)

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

        return cands
            .sortedBy { it.prio * 25000.0 + it.minD }
            .take(360)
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
        "footway", "pedestrian", "steps", "path", "cycleway",
        "corridor", "bridleway", "proposed", "construction", "platform", "track"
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
        if (cRoads.isNotEmpty() && fastM(cLat, cLng, centerLat, centerLng) < 330.0) {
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
            setRequestProperty("User-Agent", "MotoHUD-Rokid-VN/5.3")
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
                val prio = when {
                    hw.startsWith("trunk") || hw.startsWith("primary") || hw.startsWith("secondary") -> 0
                    hw.startsWith("tertiary") || nm.isNotBlank() -> 1
                    else -> 2
                }
                list.add(Pair(prio * 25000.0 + minD, RoadPoly(nm, pts)))
            }
            list.sortedBy { it.first }.take(300).map { it.second }
        } finally {
            conn.disconnect()
        }
    }

    fun sliceForGlasses(uLat: Double, uLng: Double, pool: List<RoadPoly>): List<RoadPoly> {
        if (pool.isEmpty()) return emptyList()
        val cosLat = cos(Math.toRadians(uLat)).coerceAtLeast(0.2)
        val near = ArrayList<Pair<Double, RoadPoly>>(64)
        for (r in pool) {
            if (r.pts.size < 2) continue
            var minD = Double.MAX_VALUE
            for (i in 0 until r.pts.size - 1) {
                val d = OfflineRoadDb.segDistM(uLat, uLng, r.pts[i].lat, r.pts[i].lng, r.pts[i + 1].lat, r.pts[i + 1].lng, cosLat)
                if (d < minD) minD = d
            }
            if (minD <= 260.0) {
                near.add(Pair(minD + (if (r.name.isNotBlank()) -28.0 else 0.0), r))
            }
        }
        return near.sortedBy { it.first }.take(42).map { it.second }
    }

    private fun fastM(a1: Double, o1: Double, a2: Double, o2: Double): Double {
        val dy = (a2 - a1) * 111320.0
        val dx = (o2 - o1) * 111320.0 * cos(Math.toRadians((a1 + a2) * 0.5))
        return sqrt(dx * dx + dy * dy)
    }
}

object GraphRouteMatcher {

    @Volatile var latestInstructionHint: String = ""
    @Volatile var activeFullRoutePoints: List<LatLng> = emptyList()

    private val DIAC_RE = Regex("""\p{InCombiningDiacriticalMarks}+""")
    private val NON_ALNUM = Regex("""[^a-z0-9/\s]""")
    private val SP_RE = Regex("""\s+""")
    private val TARGET_RE = Regex("""(?:vào|sang|về hướng|hướng|onto|toward|towards)\s+(.+)$""", RegexOption.IGNORE_CASE)
    private val ALLEY_RE = Regex("""^(hem|ngo|ngach)\s+(\d+[a-z0-9/]*)""")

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
        val hasTurn = man in setOf("left", "sharp left", "slight left", "right", "sharp right", "slight right", "uturn")
        val effStep = if (stepDistM > 3.0) stepDistM else 45.0
        val maxMain = if (hasTurn && effStep <= 210.0) effStep.coerceIn(14.0, 210.0) else 195.0
        val sLa = 48.0 / 111320.0
        val sLo = 48.0 / (111320.0 * cosLat)

        var sR = -1; var sS = 0; var sFwd = true; var sPt = LatLng(uLat, uLng); var bestSc = Double.MAX_VALUE
        for (r in pool.indices) {
            if (uLat < ix.mnLa[r] - sLa || uLat > ix.mxLa[r] + sLa || uLng < ix.mnLo[r] - sLo || uLng > ix.mxLo[r] + sLo) continue
            val pts = pool[r].pts
            for (i in 0 until pts.size - 1) {
                val (qPt, qD) = projSeg(uLat, uLng, pts[i], pts[i + 1], cosLat)
                if (qD > 44.0) continue
                val fb = brg(pts[i].lat, pts[i].lng, pts[i + 1].lat, pts[i + 1].lng)
                val df = angDiff(brgDeg, fb)
                val dr = angDiff(brgDeg, (fb + 180f) % 360f)
                val ma = minOf(df, dr)
                if (ma > 74f) continue
                val sc = qD + ma * 0.35
                if (sc < bestSc) {
                    bestSc = sc; sR = r; sS = i; sFwd = df <= dr; sPt = qPt
                }
            }
        }
        if (sR < 0) return fallbackVec(uLat, uLng, brgDeg, effStep, man, cosLat)

        val sPts = pool[sR].pts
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
        val initBrg = if (sFwd) brg(sPts[sS].lat, sPts[sS].lng, sPts[sS + 1].lat, sPts[sS + 1].lng)
                      else brg(sPts[sS + 1].lat, sPts[sS + 1].lng, sPts[sS].lat, sPts[sS].lng)

        val traced = ArrayList<TV>(36).apply { add(TV(sPt, 0.0, initBrg, sR)) }
        val vis = HashSet<Int>().apply { add(sR) }
        val limM = if (hasTurn && effStep <= 210.0) (maxMain + 34.0).coerceAtMost(235.0) else 195.0
        val jLa = 24.0 / 111320.0
        val jLo = 24.0 / (111320.0 * cosLat)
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
                val maxA = if (same) 82f else 62f
                for (v in cp.indices) {
                    val dn = fastM(lastP.lat, lastP.lng, cp[v].lat, cp[v].lng)
                    if (dn > 22.0) continue
                    for (df in listOf(true, false)) {
                        val si = if (df) v + 1 else v - 1
                        if (si !in cp.indices) continue
                        if (fastM(cp[v].lat, cp[v].lng, cp[si].lat, cp[si].lng) < 1.0) continue
                        val ang = angDiff(lastB, brg(cp[v].lat, cp[v].lng, cp[si].lat, cp[si].lng))
                        if (ang > maxA) continue
                        val sc = dn + ang * 0.42 + (if (same) -24.0 else 0.0)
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
                val out = ArrayList<LatLng>(traced.size + bPts.size + 2)
                if (backPt != null) out.add(backPt)
                for (k in 0..cutIdx) addDist(out, traced[k].pt)
                for (bp in bPts) addDist(out, bp)
                if (out.size >= 2) return out
            }
        }

        val out = ArrayList<LatLng>(traced.size + 4)
        if (backPt != null) out.add(backPt)
        var endB = initBrg; var reached = 0.0
        for (i in traced.indices) {
            val tv = traced[i]
            if (tv.dM <= maxMain || i == 0) {
                addDist(out, tv.pt); endB = tv.brg; reached = tv.dM
            } else {
                val pv = traced[i - 1]
                val rt = ((maxMain - pv.dM) / (tv.dM - pv.dM).coerceAtLeast(0.1)).coerceIn(0.0, 1.0)
                addDist(out, LatLng(pv.pt.lat + (tv.pt.lat - pv.pt.lat) * rt, pv.pt.lng + (tv.pt.lng - pv.pt.lng) * rt))
                endB = tv.brg; reached = maxMain; break
            }
        }
        if (reached + 6.0 < maxMain && out.isNotEmpty()) {
            val tip = out.last()
            val rem = (maxMain - reached).coerceIn(25.0, 175.0)
            val rd = Math.toRadians(endB.toDouble())
            addDist(out, LatLng(tip.lat + (rem * cos(rd)) / 111320.0, tip.lng + (rem * sin(rd)) / (111320.0 * cosLat)))
        }
        if (hasTurn && effStep <= 190.0 && out.size >= 2) {
            val tip = out.last()
            val td = idealAngle(man)
            if (td != 0f) {
                val tr = Math.toRadians(((endB + td + 360f) % 360f).toDouble())
                addDist(out, LatLng(tip.lat + (52.0 * cos(tr)) / 111320.0, tip.lng + (52.0 * sin(tr)) / (111320.0 * cosLat)))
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
        val minW = (targetM - 36.0).coerceAtLeast(0.0)
        val maxW = targetM + 34.0
        val ideal = idealAngle(man)
        val pLa = 18.0 / 111320.0
        val pLo = 18.0 / (111320.0 * cosLat)
        var bestSc = Double.MAX_VALUE; var bestK = -1; var bestB: List<LatLng>? = null

        for (k in 1 until traced.size) {
            val tv = traced[k]
            if (tv.dM < minW || tv.dM > maxW) continue
            for (r in pool.indices) {
                if (r == tv.rIdx) continue
                if (tv.pt.lat < ix.mnLa[r] - pLa || tv.pt.lat > ix.mxLa[r] + pLa ||
                    tv.pt.lng < ix.mnLo[r] - pLo || tv.pt.lng > ix.mxLo[r] + pLo) continue
                val rp = pool[r].pts
                if (rp.size < 2) continue
                val nMatch = matchName(ix.norms[r], tNorm)
                for (v in rp.indices) {
                    val dj = fastM(tv.pt.lat, tv.pt.lng, rp[v].lat, rp[v].lng)
                    if (dj > 16.0) continue
                    for (df in listOf(true, false)) {
                        val bt = traceBranch(rp, v, df, 90.0)
                        if (bt.size < 2) continue
                        val lp = bt[minOf(2, bt.size - 1)]
                        val st = signedDelta(tv.brg, brg(bt[0].lat, bt[0].lng, lp.lat, lp.lng))
                        val ok = when (man) {
                            "left", "sharp left" -> st in -165f..(if (nMatch) -10f else -22f)
                            "right", "sharp right" -> st in (if (nMatch) 10f else 22f)..165f
                            "slight left" -> st in -120f..-8f
                            "slight right" -> st in 8f..120f
                            "uturn" -> abs(st) >= 120f
                            else -> abs(st) <= 45f
                        }
                        if (!ok) continue
                        val sc = abs(tv.dM - targetM) * 1.15 + abs(st - ideal) * 0.42 + dj * 0.9 + (if (nMatch) -120.0 else 0.0)
                        if (sc < bestSc) {
                            bestSc = sc; bestK = k; bestB = bt
                        }
                    }
                }
            }
        }
        return if (bestK >= 1 && bestB != null) Pair(bestK, bestB!!) else null
    }

    private fun traceBranch(pts: List<LatLng>, sIdx: Int, fwd: Boolean, maxM: Double): List<LatLng> {
        val out = ArrayList<LatLng>(16)
        var pv = pts[sIdx]; out.add(pv); var acc = 0.0
        var i = if (fwd) sIdx + 1 else sIdx - 1
        while (i in pts.indices && acc < maxM) {
            val nx = pts[i]
            val d = fastM(pv.lat, pv.lng, nx.lat, nx.lng)
            if (d > 0.5) {
                if (acc + d >= maxM) {
                    val r = ((maxM - acc) / d).coerceIn(0.0, 1.0)
                    out.add(LatLng(pv.lat + (nx.lat - pv.lat) * r, pv.lng + (nx.lng - pv.lng) * r))
                    break
                }
                out.add(nx); acc += d; pv = nx
            }
            i += if (fwd) 1 else -1
        }
        return out
    }

    private fun trySliceFull(uLat: Double, uLng: Double, brgDeg: Float): List<LatLng>? {
        val pts = activeFullRoutePoints
        if (pts.size < 2) return null
        val cosLat = cos(Math.toRadians(uLat)).coerceAtLeast(0.2)
        var bI = -1; var bPt = LatLng(uLat, uLng); var bD = Double.MAX_VALUE
        for (i in 0 until pts.size - 1) {
            val (qp, qd) = projSeg(uLat, uLng, pts[i], pts[i + 1], cosLat)
            if (qd > 38.0 || angDiff(brgDeg, brg(pts[i].lat, pts[i].lng, pts[i + 1].lat, pts[i + 1].lng)) > 72f) continue
            if (qd < bD) { bD = qd; bI = i; bPt = qp }
        }
        if (bI < 0) return null
        val sl = ArrayList<LatLng>(40).apply { add(pts[bI]); addDist(this, bPt) }
        var acc = 0.0; var pv = bPt
        for (k in (bI + 1) until pts.size) {
            val d = fastM(pv.lat, pv.lng, pts[k].lat, pts[k].lng)
            if (d > 0.5) {
                addDist(sl, pts[k]); acc += d; pv = pts[k]
                if (acc >= 225.0) break
            }
        }
        return if (sl.size >= 2) sl else null
    }

    private fun fallbackVec(uLat: Double, uLng: Double, brgDeg: Float, stepM: Double, man: String, cosLat: Double): List<LatLng> {
        val out = ArrayList<LatLng>(3).apply { add(LatLng(uLat, uLng)) }
        val rd = Math.toRadians(brgDeg.toDouble())
        val dA = (if (stepM > 5.0) stepM else 135.0).coerceIn(42.0, 155.0)
        val mLa = uLat + (dA * cos(rd)) / 111320.0
        val mLo = uLng + (dA * sin(rd)) / (111320.0 * cosLat)
        out.add(LatLng(mLa, mLo))
        val td = idealAngle(man)
        if (td != 0f && stepM <= 185.0) {
            val tr = Math.toRadians(((brgDeg + td + 360f) % 360f).toDouble())
            out.add(LatLng(mLa + (48.0 * cos(tr)) / 111320.0, mLo + (48.0 * sin(tr)) / (111320.0 * cosLat)))
        }
        return out
    }

    private fun idealAngle(man: String): Float = when (man) {
        "left" -> -88f; "sharp left" -> -115f; "slight left" -> -42f
        "right" -> 88f; "sharp right" -> 115f; "slight right" -> 42f; "uturn" -> -172f; else -> 0f
    }

    private fun projSeg(uLa: Double, uLo: Double, a: LatLng, b: LatLng, cosLat: Double): Pair<LatLng, Double> {
        val ax = (a.lng - uLo) * 111320.0 * cosLat; val ay = (a.lat - uLa) * 111320.0
        val vx = (b.lng - uLo) * 111320.0 * cosLat - ax; val vy = (b.lat - uLa) * 111320.0 - ay
        val l2 = vx * vx + vy * vy
        val t = if (l2 > 0.01) ((-ax * vx - ay * vy) / l2).coerceIn(0.0, 1.0) else 0.0
        return Pair(LatLng(a.lat + t * (b.lat - a.lat), a.lng + t * (b.lng - a.lng)), hypot(ax + t * vx, ay + t * vy))
    }

    private fun extractTarget(inst: String): String {
        if (inst.isBlank()) return ""
        val cl = inst.lines().firstOrNull().orEmpty().trim()
        val raw = (TARGET_RE.find(cl)?.groupValues?.getOrNull(1) ?: cl).substringBefore("(").substringBefore("•").trim()
        return normVn(raw)
    }

    private fun matchName(rN: String, tN: String): Boolean {
        if (rN.length < 3 || tN.length < 3) return false
        if (rN == tN) return true
        val ta = ALLEY_RE.find(tN)?.value
        if (ta != null) return rN.startsWith(ta)
        if (ALLEY_RE.containsMatchIn(rN)) return false
        return rN.contains(tN) || tN.contains(rN)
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

    private fun addDist(l: MutableList<LatLng>, p: LatLng) {
        if (l.isEmpty() || fastM(l.last().lat, l.last().lng, p.lat, p.lng) > 0.6) l.add(p)
    }

    private fun fastM(a1: Double, o1: Double, a2: Double, o2: Double): Double =
        hypot((o2 - o1) * 111320.0 * cos(Math.toRadians((a1 + a2) * 0.5)), (a2 - a1) * 111320.0)

    private fun brg(a1: Double, o1: Double, a2: Double, o2: Double): Float {
        val p1 = Math.toRadians(a1); val p2 = Math.toRadians(a2); val dl = Math.toRadians(o2 - o1)
        return ((Math.toDegrees(atan2(sin(dl) * cos(p2), cos(p1) * sin(p2) - sin(p1) * cos(p2) * cos(dl))) + 360.0) % 360.0).toFloat()
    }

    private fun angDiff(a: Float, b: Float): Float {
        val d = abs(a - b) % 360f
        return if (d > 180f) 360f - d else d
    }

    private fun signedDelta(f: Float, t: Float): Float {
        var d = (t - f) % 360f
        if (d > 180f) d -= 360f
        if (d < -180f) d += 360f
        return d
    }
}
