// SPDX-License-Identifier: GPL-3.0-only
// Gesture decoder following SHARK2 (Kristensson & Zhai, UIST 2004; Kristensson 2007),
// Quinn & Zhai (HCI 2018) turning-point alignment, Bi & Zhai (CHI 2013) Bayesian Touch,
// Sakoe-Chiba banded DTW for velocity/overshoot invariance, and FlorisBoard/Desticourt
// tangent heading agreement.
//
// Two-stage architecture (1.6.2):
// - Stage 1 scans the lexicon via (first, last)-letter index with precomputed pairwise
//   key distances, per-gesture keyD2 lookup tables, and dual sharp/motor templates
//   (v1.6.1 corner-cutting model) to find the top candidates in ~3-5 ms.
// - Stage 2 rescores the top 32 candidates (< 0.5 ms) with multi-pull motor templates
//   (0.0 / 0.20 / 0.36), Sakoe-Chiba banded DTW (location & scale-free shape),
//   quadratic Gaussian spatial likelihood, motor-aligned DTW with non-collapse penalty,
//   bidirectional corner/salient-key alignment, final-stroke suffix direction, and
//   overshoot-tolerant endpoint scoring.
package ru.klaviatura.glide

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** a letter key on the visible keyboard; coordinates are key centers */
data class GKey(val ch: Char, val cx: Float, val cy: Float, val w: Float, val h: Float)

/**
 * Memory-compact lexicon (1.2.3): all words in one ByteArray + offsets, FloatArray frequencies,
 * IntArray open-addressing hash for lookups and (first, last)-letter IntArray lists (1.6.2).
 */
class Lexicon(val lang: String) {
    private var buf = ByteArray(1 shl 16); private var bufLen = 0
    private var off = IntArray(1024); private var lf = FloatArray(1024)
    var size = 0; private set
    private var table = IntArray(2048) { -1 }
    // 1.6.2: index by (first, last) letter — same memory as firstLists, ~10x fewer words scanned per gesture
    private val firstLastLists = HashMap<Char, HashMap<Char, IntList>>()
    // Separate frequency-independent index for long forms.
    private val longFirstLists = HashMap<Char, IntList>()
    private val longFirstLastLists = HashMap<Char, HashMap<Char, IntList>>()
    private val longMidLists = HashMap<Char, HashMap<Char, HashMap<Char, HashMap<Char, IntList>>>>()
    var maxLog = 1f
    // 1.4.0: own alphabet per lexicon (1 byte per letter for any script)
    private val b2c = CharArray(256)
    private val fast = IntArray(0x530)
    private val slow = HashMap<Char, Int>()
    private var nCodes = 0

    class IntList { var a = IntArray(16); var n = 0
        fun add(v: Int) { if (n == a.size) a = a.copyOf(n * 2); a[n++] = v } }

    /** word list facade (strings are created on access) */
    val words: List<String> = object : AbstractList<String>() {
        override val size get() = this@Lexicon.size
        override fun get(index: Int) = word(index)
    }
    val logf: FloatArray get() = lf
    val byFirstLast: Map<Char, Map<Char, IntList>> get() = firstLastLists
    val byLongFirst: Map<Char, IntList> get() = longFirstLists
    val byLongFirstLast: Map<Char, Map<Char, IntList>> get() = longFirstLastLists
    val byLongMid: Map<Char, Map<Char, Map<Char, Map<Char, IntList>>>> get() = longMidLists
    /**
     * 1.6.0: words added or boosted after the bulk load (modern words, slang, words the user taught).
     */
    private val extraFirstLists = HashMap<Char, IntList>()
    private val inExtra = HashSet<Int>()
    val byFirstExtra: Map<Char, IntList> get() = extraFirstLists
    private var sealed = false
    private fun markExtra(i: Int) { if (sealed && inExtra.add(i)) extraFirstLists.getOrPut(charAt(i, 0)) { IntList() }.add(i) }

    private fun code(c: Char): Int = if (c.code < fast.size) fast[c.code] else slow[c] ?: 0
    private fun codeOrAdd(c: Char): Int {
        code(c).let { if (it != 0) return it }
        if (nCodes >= 255) return 0
        val v = ++nCodes; b2c[v] = c
        if (c.code < fast.size) fast[c.code] = v else slow[c] = v
        return v
    }
    // raw access for the decoder's hot loop (no allocation, no hashing)
    val codeCount: Int get() = nCodes
    fun charOfCode(code: Int): Char = b2c[code]
    fun rawBuf(): ByteArray = buf
    fun rawOffsets(): IntArray = off
    fun rawEnd(): Int = bufLen
    fun word(i: Int): String { val o = off[i]; val l = len(i); return String(CharArray(l) { b2c[buf[o + it].toInt() and 0xFF] }) }
    fun charAt(i: Int, k: Int): Char = b2c[buf[off[i] + k].toInt() and 0xFF]
    fun length(i: Int) = len(i)
    fun firstChar(i: Int) = charAt(i, 0)
    private fun len(i: Int) = (if (i + 1 < size) off[i + 1] else bufLen) - off[i]

    private fun hash(w: CharSequence): Int { var h = 0; for (c in w) h = h * 31 + c.code; return h and 0x7fffffff }
    private fun eq(i: Int, w: CharSequence): Boolean {
        val l = len(i); if (l != w.length) return false
        val o = off[i]; for (k in 0 until l) if ((buf[o + k].toInt() and 0xFF) != code(w[k])) return false; return true
    }
    private fun find(w: CharSequence): Int {
        for (c in w) if (code(c) == 0) return -1
        val m = table.size - 1; var p = hash(w) and m
        while (true) { val v = table[p]; if (v < 0) return -1; if (eq(v, w)) return v; p = (p + 1) and m }
    }
    private fun put(i: Int, w: CharSequence) {
        val m = table.size - 1; var p = hash(w) and m
        while (table[p] >= 0) p = (p + 1) and m
        table[p] = i
    }
    private fun grow() {
        val t = IntArray(table.size * 2) { -1 }; table = t
        for (i in 0 until size) put(i, word(i))
    }

    fun contains(w: String) = find(w) >= 0
    fun indexOf(w: String) = find(w)

    /** Add a domain word, or raise an existing form's frequency so it is not buried by corpus noise. */
    fun addOrBoost(word: String, count: Long) {
        if (word.isEmpty()) return
        val value = ln(1.0 + count).toFloat()
        val existing = find(word)
        if (existing >= 0) {
            if (value > lf[existing]) { lf[existing] = value; markExtra(existing) }
            maxLog = max(maxLog, value)
        } else {
            add(word, count)
        }
    }

    fun add(word: String, count: Long) {
        if (word.isEmpty() || find(word) >= 0) return
        for (c in word) if (codeOrAdd(c) == 0) return
        val i = size
        if (i + 1 >= off.size) { off = off.copyOf(off.size * 2); lf = lf.copyOf(lf.size * 2) }
        while (bufLen + word.length > buf.size) buf = buf.copyOf(buf.size * 2)
        for (k in word.indices) buf[bufLen + k] = code(word[k]).toByte(); off[i] = bufLen; bufLen += word.length
        val l = ln(1.0 + count).toFloat(); lf[i] = l; maxLog = max(maxLog, l)
        size++
        if (size * 2 > table.size) grow() else put(i, word)
        val lastLetter = word.lastOrNull { it.isLetter() } ?: word.last()
        firstLastLists.getOrPut(word[0]) { HashMap() }
            .getOrPut(lastLetter) { IntList() }.add(i)
        if (word.length >= LONG_WORD_MIN_LENGTH) {
            longFirstLists.getOrPut(word[0]) { IntList() }.add(i)
            longFirstLastLists.getOrPut(word[0]) { HashMap() }
                .getOrPut(lastLetter) { IntList() }.add(i)
            longMidLists.getOrPut(word[0]) { HashMap() }
                .getOrPut(lastLetter) { HashMap() }
                .getOrPut(word[word.length / 2]) { HashMap() }
                .getOrPut(word[word.length / 4]) { IntList() }.add(i)
        }
        markExtra(i)
    }

    /** release slack after bulk loading */
    fun trim() { sealed = true; buf = buf.copyOf(bufLen); off = off.copyOf(size + 1); lf = lf.copyOf(size + 1)
        firstLastLists.values.forEach { byLast -> byLast.values.forEach { it.a = it.a.copyOf(it.n) } }
        longFirstLists.values.forEach { it.a = it.a.copyOf(it.n) }
        longFirstLastLists.values.forEach { byLast ->
            byLast.values.forEach { it.a = it.a.copyOf(it.n) }
        }
        longMidLists.values.forEach { byLast -> byLast.values.forEach { byMid -> byMid.values.forEach { byQ -> byQ.values.forEach { it.a = it.a.copyOf(it.n) } } } }
    }

    companion object {
        const val LONG_WORD_MIN_LENGTH = 6
        fun parse(lang: String, lines: Sequence<String>): Lexicon {
            val lex = Lexicon(lang)
            for (line in lines) {
                val t = line.indexOf('	'); if (t <= 0) continue
                lex.add(line.substring(0, t), line.substring(t + 1).trim().toLongOrNull() ?: 1L)
            }
            lex.trim()
            return lex
        }
    }
}

/** positional mapping between ЙЦУКЕН and QWERTY, used to offer words of the "other" language on the visible layout */
object CrossLayout {
    private val lat = listOf("qwertyuiop", "asdfghjkl", "zxcvbnm")
    private val cyr = listOf("йцукенгшщз", "фывапролд", "ячсмить")
    val latToCyr = HashMap<Char, Char>().apply { for (r in lat.indices) for (i in lat[r].indices) put(lat[r][i], cyr[r][i]) }
    val cyrToLat = HashMap<Char, Char>().apply { latToCyr.forEach { (k, v) -> put(v, k) } }
}

/** compact base bigram LM (Leipzig news corpora 2023, CC BY) for context reranking and next-word prediction */
class BigramLM {
    private val vocab = Lexicon("lm")
    private var keys = LongArray(0); private var counts = IntArray(0); private var totals = IntArray(0)
    private var maxLog = 1.0
    private var pk = LongArray(1024); private var pc = IntArray(1024); private var pn = 0

    private fun id(w: String): Int { vocab.add(w, 1); return vocab.indexOf(w) }

    fun add(prev: String, w: String, c: Int) {
        if (pn == pk.size) { pk = pk.copyOf(pn * 2); pc = pc.copyOf(pn * 2) }
        pk[pn] = (id(prev).toLong() shl 32) or id(w).toLong(); pc[pn] = c; pn++
        maxLog = maxOf(maxLog, ln(1.0 + c))
    }

    fun finish() {
        val order = (0 until pn).sortedBy { pk[it] }
        keys = LongArray(pn) { pk[order[it]] }; counts = IntArray(pn) { pc[order[it]] }
        totals = IntArray(vocab.size); for (i in 0 until pn) totals[(keys[i] ushr 32).toInt()] += counts[i]
        pk = LongArray(0); pc = IntArray(0); vocab.trim()
    }

    private fun lower(k: Long): Int { var lo = 0; var hi = keys.size; while (lo < hi) { val m = (lo + hi) ushr 1; if (keys[m] < k) lo = m + 1 else hi = m }; return lo }

    /** 0..1 association strength of prev -> w; uses P(w|prev) so frequent words don't dominate */
    fun score(prev: String?, w: String): Double {
        if (prev == null) return 0.0
        val a = vocab.indexOf(prev); if (a < 0) return 0.0
        val b = vocab.indexOf(w); if (b < 0) return 0.0
        val k = (a.toLong() shl 32) or b.toLong(); val i = lower(k)
        if (i >= keys.size || keys[i] != k) return 0.0
        val c = counts[i]
        return (0.5 * ln(1.0 + c) / maxLog + 0.5 * c.toDouble() / totals[a]).coerceIn(0.0, 1.0)
    }

    fun next(prev: String, n: Int): List<String> {
        val a = vocab.indexOf(prev); if (a < 0) return emptyList()
        val s = lower(a.toLong() shl 32); var e = s; while (e < keys.size && (keys[e] ushr 32).toInt() == a) e++
        return (s until e).sortedByDescending { counts[it] }.take(n).map { vocab.word((keys[it] and 0xffffffffL).toInt()) }
    }

    companion object {
        fun parse(lines: Sequence<String>) = BigramLM().apply {
            for (l in lines) { val p = l.split('	'); if (p.size == 3) add(p[0], p[1], p[2].toIntOrNull() ?: continue) }
            finish()
        }
    }
}

data class GlideCandidate(val word: String, val lang: String, val cost: Double, val cross: Boolean)

/** learned data: word/bigram counts, forgotten words and user's gesture bias (in key widths) */
interface GlideLearning {
    fun wordBoost(word: String): Double
    fun bigramBoost(prev: String?, word: String): Double
    fun isForgotten(word: String): Boolean
    val biasX: Float
    val biasY: Float
}

class GlideDecoder(val keys: List<GKey>) {
    private val keyByChar = HashMap<Char, GKey>().apply { this@GlideDecoder.keys.forEach { put(it.ch, it) } }
    val kw: Float = keys.map { it.w }.sorted().let { if (it.isEmpty()) 1f else it[it.size / 2] }
    val kh: Float = keys.map { it.h }.sorted().let { if (it.isEmpty()) 1f else it[it.size / 2] }

    /** last trimmed (bias-corrected) path, used for learning the user's style */
    var lastStart: Pair<Float, Float>? = null; private set
    var lastEnd: Pair<Float, Float>? = null; private set

    private fun keyFor(c: Char, cross: Boolean): GKey? {
        val ch = if (c == 'ё') 'е' else c
        keyByChar[ch]?.let { return it }
        keyByChar[Fold.fold(ch)]?.let { return it }
        if (!cross) return null
        return (CrossLayout.latToCyr[ch] ?: CrossLayout.cyrToLat[ch] ?: Fold.fold(ch).let { CrossLayout.latToCyr[it] ?: CrossLayout.cyrToLat[it] })?.let { keyByChar[it] }
    }

    // key centers in key units (x / key width, y / key height): distances are isotropic in "keys"
    private val kux = FloatArray(keys.size) { keys[it].cx / kw }
    private val kuy = FloatArray(keys.size) { keys[it].cy / kh }
    private val keyCount = keys.size
    // precomputed pairwise key distances in key units (eliminates sqrt in hot scan/template loops)
    private val keyDist = FloatArray(keyCount * keyCount).apply {
        for (a in 0 until keyCount) {
            val ax = kux[a]; val ay = kuy[a]; val row = a * keyCount
            for (b in 0 until keyCount) {
                val dx = ax - kux[b]; val dy = ay - kuy[b]
                this[row + b] = sqrt(dx * dx + dy * dy)
            }
        }
    }
    private val keyIdx = HashMap<GKey, Int>().apply { this@GlideDecoder.keys.forEachIndexed { i, k -> put(k, i) } }
    private val idxCache = arrayOf(HashMap<Char, Int>(), HashMap<Char, Int>())
    private fun idx(c: Char, cross: Boolean): Int = idxCache[if (cross) 1 else 0].getOrPut(c) {
        if (Fold.isJoiner(c)) -2 else keyFor(c, cross)?.let { keyIdx[it] } ?: -1
    }

    private fun nearestLetterDist(x: Float, y: Float): Float {
        var best = Float.MAX_VALUE
        for (k in keys) {
            val dx = (x - k.cx) / k.w; val dy = (y - k.cy) / k.h
            val d = dx * dx + dy * dy
            if (d < best) best = d
        }
        return sqrt(best)
    }

    /** remove accidental beginnings/ends on function keys (globe, space, ?123, shift): points far from any letter key */
    fun trim(xs: FloatArray, ys: FloatArray): Pair<FloatArray, FloatArray>? {
        var s = 0; var e = xs.size - 1
        while (s <= e && nearestLetterDist(xs[s], ys[s]) > 0.72f) s++
        while (e >= s && nearestLetterDist(xs[e], ys[e]) > 0.72f) e--
        if (s > e) return null
        return xs.copyOfRange(s, e + 1) to ys.copyOfRange(s, e + 1)
    }

    /** index of the first clear direction change (> ~40 degrees), measured over about one key width */
    fun firstCorner(xs: FloatArray, ys: FloatArray): Int {
        val span = kw * 0.8f
        var j = 1
        while (j < xs.size && dist(xs[0], ys[0], xs[j], ys[j]) < span) j++
        if (j >= xs.size) return -1
        val dx0 = xs[j] - xs[0]; val dy0 = ys[j] - ys[0]; val l0 = sqrt(dx0 * dx0 + dy0 * dy0)
        var i = j
        while (i < xs.size) {
            var k = i + 1
            while (k < xs.size && dist(xs[i], ys[i], xs[k], ys[k]) < span) k++
            if (k >= xs.size) return -1
            val dx = xs[k] - xs[i]; val dy = ys[k] - ys[i]; val l = sqrt(dx * dx + dy * dy)
            val cos = (dx * dx0 + dy * dy0) / (l * l0)
            if (cos < 0.77f) return i
            i++
        }
        return -1
    }

    /** out-of-vocabulary fallback: letters under the start, every clear turn and the end of the path */
    fun rawGuess(rawX: IntArray, rawY: IntArray, n: Int): String? {
        if (n < 2 || keys.isEmpty()) return null
        val (xs, ys) = trim(FloatArray(n) { rawX[it].toFloat() }, FloatArray(n) { rawY[it].toFloat() }) ?: return null
        val (px, py) = resample(xs, ys, N)
        fun near(x: Float, y: Float) = keys.minByOrNull { dist(x, y, it.cx, it.cy) }!!.ch
        val sb = StringBuilder().append(near(px[0], py[0]))
        val step = maxOf(1, (N * kw * 0.5f / maxOf(length(xs, ys), 1f)).toInt())
        for (i in step until N - step) {
            val ax = px[i] - px[i - step]; val ay = py[i] - py[i - step]
            val bx = px[i + step] - px[i]; val by = py[i + step] - py[i]
            val la = sqrt(ax * ax + ay * ay); val lb = sqrt(bx * bx + by * by)
            if (la < 1e-3f || lb < 1e-3f) continue
            if ((ax * bx + ay * by) / (la * lb) < 0.5f) { val c = near(px[i], py[i]); if (sb.last() != c) sb.append(c) }
        }
        val e = near(px[N - 1], py[N - 1]); if (sb.last() != e || sb.length == 1) sb.append(e)
        return sb.toString().takeIf { it.length >= 2 }
    }

    // ---- speed tables built once per layout ----
    private val codeMaps = arrayOf(java.util.IdentityHashMap<Lexicon, IntArray>(), java.util.IdentityHashMap<Lexicon, IntArray>())
    private fun codeMap(lex: Lexicon, cross: Boolean): IntArray {
        val m = codeMaps[if (cross) 1 else 0]
        val old = m[lex]
        if (old != null && old.size == lex.codeCount + 1) return old
        val arr = IntArray(lex.codeCount + 1) { -1 }
        for (c in 1..lex.codeCount) arr[c] = idx(lex.charOfCode(c), cross)
        m[lex] = arr
        return arr
    }
    private val dtwA = DoubleArray(N); private val dtwB = DoubleArray(N)
    private val seqBuf = IntArray(64)
    private val segAx = FloatArray(64); private val segAy = FloatArray(64)
    private val segVx = FloatArray(64); private val segVy = FloatArray(64)
    private val segInvL2 = FloatArray(64)
    /** pulled key skeleton, resampled into the SHARK2 template (no per-word allocation) */
    private val skx = FloatArray(160)
    private val sky = FloatArray(160)
    /** second template: the same word with corners pulled toward the chord */
    private val mx = FloatArray(N)
    private val my = FloatArray(N)
    /** scratch arrays for Stage 2 banded DTW & normalized shape */
    private val s2Prev = DoubleArray(N)
    private val s2Cur = DoubleArray(N)
    private val s2Qx = FloatArray(N)
    private val s2Qy = FloatArray(N)
    private val s2Skx = FloatArray(64)
    private val s2Sky = FloatArray(64)

    @Volatile var lastTruncated = false; private set
    @Volatile var lastAborted = false; private set
    @Volatile var lastScanned = 0; private set

    private class Elig(
        val a: IntArray, val n: Int,
        val startExtra: Double, val endExtra: Double, val proximity: Float
    )

    /** per-gesture (per path variant) data shared by scan and Stage 2 rescoring */
    private class Ctx(
        val px: FloatArray, val py: FloatArray, val pathLen: Float, val near: FloatArray, val dwell: FloatArray,
        val endDist: FloatArray, val startDist: FloatArray, val nnTight: IntArray, val nnLoose: IntArray, val len: Int,
        val variantPenalty: Double, val qx: FloatArray, val qy: FloatArray,
        val advStep: IntArray, val keyD2: FloatArray,
        // precomputed path features for Stage 2 (and proportional shape)
        val psx: FloatArray, val psy: FloatArray, val pScale: Float,
        val ptx: FloatArray, val pty: FloatArray,
        val hasEndDir: Boolean, val endDirX: Float, val endDirY: Float,
        val cornerCount: Int, val cornerX: FloatArray, val cornerY: FloatArray, val cornerSharp: FloatArray
    )

    private class CandMeta(val g: Ctx, val seq: IntArray)

    private class State(
        val max: Int, val deadline: Long, val abort: (() -> Boolean)?, val learning: GlideLearning?, val prev: String?
    ) {
        val best = HashMap<String, GlideCandidate>()
        val meta = HashMap<String, CandMeta>()
        val topK = (max + 14).coerceAtLeast(32)
        val top = DoubleArray(topK) { Double.MAX_VALUE }
        var stop = false; var truncated = false; var aborted = false
        var scanned = 0; var scored = 0
    }

    private fun reachTable(dx: FloatArray, dy: FloatArray, t: Float): IntArray {
        val len = dx.size; val w = len + 1
        val t2 = t * t
        val nn = IntArray(keyCount * w)
        for (k in 0 until keyCount) {
            val o = k * w; val kx = kux[k]; val ky = kuy[k]
            nn[o + len] = len
            for (j in len - 1 downTo 0) {
                val ux = dx[j] - kx; val uy = dy[j] - ky
                nn[o + j] = if (ux * ux + uy * uy <= t2) j else nn[o + j + 1]
            }
        }
        return nn
    }

    private fun buildCtx(ux: FloatArray, uy: FloatArray, variantPenalty: Double): Ctx {
        val p = P
        val pathLen = length(ux, uy)
        val (px, py) = resample(ux, uy, N)
        val (dx, dy) = resample(ux, uy, N * 3)
        val L = dx.size
        val near = FloatArray(keyCount) { k ->
            val kx = kux[k]; val ky = kuy[k]
            var b2 = Float.MAX_VALUE
            for (i in 0 until L) {
                val ex = dx[i] - kx; val ey = dy[i] - ky
                val d2 = ex * ex + ey * ey
                if (d2 < b2) b2 = d2
            }
            sqrt(b2)
        }
        val dwell = FloatArray(keyCount)
        if (L >= 2) {
            val thr2 = 0.45f * 0.45f
            for (i in 1 until L) {
                val step = dist(dx[i - 1], dy[i - 1], dx[i], dy[i])
                if (step <= 0f) continue
                val x0 = dx[i - 1]; val y0 = dy[i - 1]; val x1 = dx[i]; val y1 = dy[i]
                for (k in 0 until keyCount) {
                    val kx = kux[k]; val ky = kuy[k]
                    val a0 = x0 - kx; val b0 = y0 - ky
                    if (a0 * a0 + b0 * b0 < thr2) { dwell[k] += step; continue }
                    val a1 = x1 - kx; val b1 = y1 - ky
                    if (a1 * a1 + b1 * b1 < thr2) dwell[k] += step
                }
            }
            for (k in 0 until keyCount) dwell[k] = max(0f, dwell[k] - 0.55f)
        }
        val sx = px[0]; val sy = py[0]; val ex = px[N - 1]; val ey = py[N - 1]
        val endDist = FloatArray(keyCount) { dist(ex, ey, kux[it], kuy[it]) }
        val startDist = FloatArray(keyCount) { dist(sx, sy, kux[it], kuy[it]) }

        // precompute reachability advance steps for every (prevKey, curKey) pair
        val sampleStep = if (L > 1) pathLen / (L - 1) else pathLen
        val advStep = IntArray(keyCount * keyCount)
        if (sampleStep > 1e-4f) {
            val factor = MIN_PATH_PROGRESS_FRACTION / sampleStep
            for (idx in advStep.indices) advStep[idx] = max(1, ceil((keyDist[idx] * factor).toDouble()).toInt())
        } else {
            advStep.fill(L)
        }

        // precompute key-to-path squared distances for O(1) DTW lookup
        val keyD2 = FloatArray(keyCount * N)
        for (k in 0 until keyCount) {
            val kx = kux[k]; val ky = kuy[k]; val baseOff = k * N
            for (i in 0 until N) {
                val rx = px[i] - kx; val ry = py[i] - ky
                keyD2[baseOff + i] = rx * rx + ry * ry
            }
        }

        // SHARK2 centroid- and RMS-scale-normalized path
        var pcx = 0f; var pcy = 0f
        for (i in 0 until N) { pcx += px[i]; pcy += py[i] }
        val invN = 1f / N; pcx *= invN; pcy *= invN
        var pVar = 0f
        for (i in 0 until N) { val rx = px[i] - pcx; val ry = py[i] - pcy; pVar += rx * rx + ry * ry }
        val pScale = max(1.0f, sqrt(pVar * invN))
        val invPScale = 1f / pScale
        val psx = FloatArray(N) { (px[it] - pcx) * invPScale }
        val psy = FloatArray(N) { (py[it] - pcy) * invPScale }

        // Tangent unit vectors along path (FlorisBoard / Desticourt)
        val ptx = FloatArray(N); val pty = FloatArray(N)
        for (i in 2 until N - 2) {
            val vx = px[i + 2] - px[i - 2]; val vy = py[i + 2] - py[i - 2]
            val l = sqrt(vx * vx + vy * vy)
            if (l > 1e-4f) { ptx[i] = vx / l; pty[i] = vy / l }
        }

        // Final-stroke direction (Russian inflectional suffix precision)
        val edx = px[N - 1] - px[N - 6]; val edy = py[N - 1] - py[N - 6]
        val edl = sqrt(edx * edx + edy * edy)
        val hasEndDir = edl >= 0.35f
        val endDirX = if (hasEndDir) edx / edl else 0f
        val endDirY = if (hasEndDir) edy / edl else 0f

        // Turning points / corners (Quinn & Zhai, HCI 2018)
        val cosArr = FloatArray(N) { 1f }
        val cw = 3
        for (i in cw until N - cw) {
            val ax = px[i] - px[i - cw]; val ay = py[i] - py[i - cw]
            val bx = px[i + cw] - px[i]; val by = py[i + cw] - py[i]
            val la = sqrt(ax * ax + ay * ay); val lb = sqrt(bx * bx + by * by)
            if (la > 0.15f && lb > 0.15f) {
                cosArr[i] = ((ax * bx + ay * by) / (la * lb)).coerceIn(-1f, 1f)
            }
        }
        val cornerX = FloatArray(10); val cornerY = FloatArray(10); val cornerSharp = FloatArray(10)
        var cornerCount = 0; var lastCi = -10
        for (i in cw + 1 until N - cw - 1) {
            val c = cosArr[i]
            if (c < 0.72f && c <= cosArr[i - 1] && c <= cosArr[i + 1]) {
                if (i - lastCi >= 3 && cornerCount < 10) {
                    cornerX[cornerCount] = px[i]; cornerY[cornerCount] = py[i]
                    cornerSharp[cornerCount] = (0.85f - c).coerceIn(0.1f, 1.8f)
                    cornerCount++; lastCi = i
                }
            }
        }

        return Ctx(
            px, py, pathLen, near, dwell, endDist, startDist,
            reachTable(dx, dy, p.nearTight), reachTable(dx, dy, p.nearMax), L,
            variantPenalty, FloatArray(N), FloatArray(N),
            advStep, keyD2, psx, psy, pScale, ptx, pty, hasEndDir, endDirX, endDirY,
            cornerCount, cornerX, cornerY, cornerSharp
        )
    }

    private fun scan(
        g: Ctx, lex: Lexicon, langPenalty: Double, st: State, tight: Boolean,
        from: Int, to: Int, longWordsOnly: Boolean = false, extraOnly: Boolean = false
    ) {
        val p = P
        val lsize = lex.size
        if (lsize == 0) return
        val cross = idx(lex.firstChar(0), false) < 0 && idx(lex.firstChar(minOf(1, lsize - 1)), false) < 0
        val keyOf = codeMap(lex, cross)
        val buf = lex.rawBuf(); val offs = lex.rawOffsets(); val bufEnd = lex.rawEnd()
        val logf = lex.logf; val maxLog = lex.maxLog
        val crossPen = if (cross) CROSS_PENALTY else 0.0
        val gateMax = if (tight) p.radius else p.radiusHard
        val nearLim = if (tight) p.nearTight else p.nearMax
        val nn = if (tight) g.nnTight else g.nnLoose
        val L = g.len; val w1 = L + 1
        val near = g.near; val dwell = g.dwell; val endDist = g.endDist
        val advStep = g.advStep; val K = keyCount
        val seq = seqBuf
        val top = st.top; val topK = st.topK
        val learning = st.learning
        val elig = ArrayList<Elig>()
        if (extraOnly) {
            for ((first, fl) in lex.byFirstExtra) {
                val firstKey = idx(first, cross)
                if (firstKey < 0) continue
                val startD = g.startDist[firstKey]
                if (startD > gateMax) continue
                val startExtra = if (startD > p.radius) p.startSoftW * (startD - p.radius) else 0.0
                elig.add(Elig(fl.a, fl.n, startExtra, 0.0, startD))
            }
        } else {
            if (longWordsOnly) {
                for ((first, byLast) in lex.byLongMid) {
                    val firstKey = idx(first, cross)
                    if (firstKey < 0) continue
                    val startD = g.startDist[firstKey]
                    if (startD > gateMax) continue
                    val startExtra = if (startD > p.radius) p.startSoftW * (startD - p.radius) else 0.0
                    for ((last, byMid) in byLast) {
                        val lastKey = idx(last, cross)
                        if (lastKey < 0) continue
                        val endD = endDist[lastKey]
                        if (endD > gateMax) continue
                        val endExtra = if (endD > p.radius) p.endSoftW * (endD - p.radius) else 0.0
                        for ((mid, byQ) in byMid) {
                            val midKey = idx(mid, cross)
                            if (midKey >= 0 && near[midKey] > MID_NEAR) continue
                            for ((q, fl) in byQ) {
                                val qKey = idx(q, cross)
                                if (qKey >= 0 && near[qKey] > MID_NEAR) continue
                                elig.add(Elig(fl.a, fl.n, startExtra, endExtra, startD + endD))
                            }
                        }
                    }
                }
            } else {
            val map = lex.byFirstLast
            for ((first, byLast) in map) {
                val firstKey = idx(first, cross)
                if (firstKey < 0) continue
                val startD = g.startDist[firstKey]
                if (startD > gateMax) continue
                val startExtra = if (startD > p.radius) p.startSoftW * (startD - p.radius) else 0.0
                for ((last, fl) in byLast) {
                    val lastKey = idx(last, cross)
                    if (lastKey < 0) continue
                    val endD = endDist[lastKey]
                    if (endD > gateMax) continue
                    val endExtra = if (endD > p.radius) p.endSoftW * (endD - p.radius) else 0.0
                    elig.add(Elig(fl.a, fl.n, startExtra, endExtra, startD + endD))
                }
            }
            }
        }
        elig.sortBy { it.proximity }
        val pos = IntArray(elig.size)
        for (ei in elig.indices) {
            val el = elig[ei]
            var lo = 0; var hi = el.n
            while (lo < hi) { val mid = (lo + hi) ushr 1; if (el.a[mid] < from) lo = mid + 1 else hi = mid }
            pos[ei] = lo
        }
        var active = elig.size
        val scanBudget = if (longWordsOnly) MAX_LONG_WORD_SCAN else Int.MAX_VALUE
        var scannedInPass = 0
        val chunkSize = if (longWordsOnly) LONG_WORD_CHUNK else CHUNK
        while (active > 0 && !st.stop && scannedInPass < scanBudget) {
            active = 0
            for (ei in elig.indices) {
                val el = elig[ei]; var fi = pos[ei]
                if (fi >= el.n) continue
                val end = min(el.n, fi + chunkSize)
                val arr = el.a
                while (fi < end && scannedInPass < scanBudget) {
                    val logicalIndex = fi++
                    val listIndex = if (longWordsOnly) {
                        if ((logicalIndex and 1) == 0) logicalIndex ushr 1
                        else el.n - 1 - (logicalIndex ushr 1)
                    } else logicalIndex
                    if (listIndex !in 0 until el.n) { fi = el.n; break }
                    val i = arr[listIndex]
                    if (longWordsOnly && i < SKIP_HEAD) continue
                    if (i >= to) {
                        if (longWordsOnly) continue
                        fi = el.n
                        break
                    }
                    if (i >= lsize) continue
                    scannedInPass++
                    st.scanned++
                    val o = offs[i]
                    val e = if (i + 1 < lsize) offs[i + 1] else bufEnd
                    val len = e - o
                    if (len <= 0) continue
                    if (extraOnly) {
                        val lastKey = keyOf[buf[e - 1].toInt() and 0xFF]
                        if (lastKey >= 0 && endDist[lastKey] > gateMax) continue
                    }
                    var m = 0; var ok = true; var miss = 0.0; var doubles = 0; var at = 0
                    for (k in 0 until len) {
                        val ki = keyOf[buf[o + k].toInt() and 0xFF]
                        if (ki == -2) continue
                        if (ki < 0 || m >= seq.size) { ok = false; break }
                        if (m > 0 && seq[m - 1] == ki) {
                            if (dwell[ki] > 0.55f) {
                                doubles++
                                if (m < seq.size) seq[m++] = ki
                            }
                            continue
                        }
                        val d = near[ki]
                        if (d > nearLim) { ok = false; break }
                        val searchFrom = if (m == 0) at else {
                            val adv = advStep[seq[m - 1] * K + ki]
                            val sf = at + adv
                            if (sf > L) L else sf
                        }
                        val reached = if (searchFrom >= L) L else nn[ki * w1 + searchFrom]
                        if (reached >= L) { ok = false; break }
                        at = reached
                        if (d > p.nearOk) miss += d - p.nearOk
                        seq[m++] = ki
                    }
                    if (!ok || m < 2 && g.pathLen > 1.2f) continue
                    if (miss > p.missMax) continue
                    val kl = seq[m - 1]
                    val endD = endDist[kl]
                    if (endD > gateMax) continue
                    val endExtra = if (!extraOnly) el.endExtra
                        else if (endD > p.radius) p.endSoftW * (endD - p.radius) else 0.0
                    val freq = (logf[i] / maxLog).toDouble().coerceIn(0.0, 1.0)
                    val rare = 1.0 - freq
                    val rareScale = if (longWordsOnly) LONG_WORD_RARE_PENALTY_SCALE else 1.0
                    val rarePen = rareScale * p.rareW * rare * rare * (0.4 + 0.12 * max(0, m - 4))
                    val base = -p.freqW * freq + langPenalty + g.variantPenalty + crossPen + el.startExtra + endExtra -
                        doubles * p.dwellBoost + rarePen
                    val worst = top[topK - 1]
                    if (worst != Double.MAX_VALUE && base + p.missW * miss - BOOST_SLACK >= worst) continue
                    val limit = if (worst == Double.MAX_VALUE) Double.MAX_VALUE else worst - base + BOOST_SLACK
                    st.scored++
                    val geo = score(seq, m, g, miss, limit, rare) ?: continue
                    val word = lex.word(i)
                    if (learning?.isForgotten(word) == true || ru.klaviatura.text.Profanity.blocks(word)) continue
                    val total = geo + base - (learning?.wordBoost(word) ?: 0.0) - (learning?.bigramBoost(st.prev, word) ?: 0.0)
                    val old = st.best[word]
                    if (old == null || old.cost > total) {
                        st.best[word] = GlideCandidate(word, lex.lang, total, cross)
                        st.meta[word] = CandMeta(g, seq.copyOf(m))
                        if (total < worst) {
                            var q = topK - 1
                            while (q > 0 && top[q - 1] > total) { top[q] = top[q - 1]; q-- }
                            top[q] = total
                        }
                    }
                }
                pos[ei] = fi
                if (fi < el.n) active++
                if (scannedInPass >= scanBudget) break
                if (System.nanoTime() > st.deadline) { st.truncated = true; st.stop = true; break }
                if (st.abort != null && st.abort.invoke()) { st.aborted = true; st.stop = true; break }
            }
        }
    }

    private fun convincing(st: State) = st.best.size >= 3 && st.top[0] <= P.looseTrigger

    @Volatile var lastTailPass = false; private set
    @Volatile var lastLoosePass = false; private set
    @Volatile var lastScored = 0; private set

    @Synchronized
    fun decode(
        rawX: IntArray, rawY: IntArray, n: Int,
        lexicons: List<Pair<Lexicon, Double>>,
        learning: GlideLearning? = null, prevWord: String? = null, max: Int = 18,
        deadlineNs: Long = Long.MAX_VALUE, abort: (() -> Boolean)? = null
    ): List<GlideCandidate> {
        lastTruncated = false; lastAborted = false; lastScanned = 0; lastLoosePass = false; lastTailPass = false; lastScored = 0
        if (n < 2 || keys.isEmpty()) return emptyList()
        val bx = (learning?.biasX ?: 0f) * kw; val by = (learning?.biasY ?: 0f) * kh
        val fx = FloatArray(n) { rawX[it] - bx }; val fy = FloatArray(n) { rawY[it] - by }
        val startedOffLetters = nearestLetterDist(fx[0], fy[0]) > 0.72f
        val (xs0, ys0) = trim(fx, fy) ?: return emptyList()
        val variants = ArrayList<Triple<FloatArray, FloatArray, Double>>()
        variants.add(Triple(xs0, ys0, 0.0))
        if (startedOffLetters) {
            val c = firstCorner(xs0, ys0)
            if (c in 1 until xs0.size - 1) variants.add(Triple(xs0.copyOfRange(c, xs0.size), ys0.copyOfRange(c, ys0.size), 0.1))
        }
        lastStart = xs0.first() to ys0.first(); lastEnd = xs0.last() to ys0.last()
        val p = P
        val st = State(max, deadlineNs, abort, learning, prevWord)
        for ((xs, ys, variantPenalty) in variants) {
            if (st.stop) break
            val ux = FloatArray(xs.size) { xs[it] / kw }; val uy = FloatArray(ys.size) { ys[it] / kh }
            val g = buildCtx(ux, uy, variantPenalty)
            val head = p.headWords
            for ((lex, langPenalty) in lexicons) {
                if (st.stop) break
                synchronized(lex) { scan(g, lex, langPenalty, st, true, 0, head) }
            }
            for ((lex, langPenalty) in lexicons) {
                if (st.stop) break
                if (lex.byFirstExtra.isNotEmpty()) synchronized(lex) { scan(g, lex, langPenalty, st, true, 0, Int.MAX_VALUE, extraOnly = true) }
            }
            if (!st.stop && !convincing(st)) {
                lastTailPass = true
                for ((lex, langPenalty) in lexicons) {
                    if (st.stop) break
                    synchronized(lex) { scan(g, lex, langPenalty, st, true, head, Int.MAX_VALUE) }
                }
            }
            if (!st.stop && !convincing(st)) {
                lastLoosePass = true
                for ((lex, langPenalty) in lexicons) {
                    if (st.stop) break
                    synchronized(lex) { scan(g, lex, langPenalty, st, false, 0, Int.MAX_VALUE) }
                }
            }
            // редкие формы: после хвоста и свободного прохода, чтобы решение о них
            // принималось так же, как в 1.6.3, и редкий проход не отменял хвостовой
            val bestSoFar = st.best.values.minOfOrNull { it.cost } ?: Double.MAX_VALUE
            if (!st.stop && bestSoFar > RARE_PASS_MIN_BEST_COST) {
                for ((lex, langPenalty) in lexicons) {
                    if (st.stop) break
                    if (lex.byLongFirst.isNotEmpty()) synchronized(lex) {
                        scan(g, lex, langPenalty, st, true, 0, Int.MAX_VALUE, longWordsOnly = true)
                    }
                }
            }
        }
        lastScanned = st.scanned; lastScored = st.scored
        lastTruncated = st.truncated; lastAborted = st.aborted
        if (st.aborted) return emptyList()
        val out = ArrayList(st.best.values)
        out.sortBy { it.cost }

        // Stage 2: Rich research-backed rescorer on top candidates (< 0.5 ms)
        if (out.size > 1 && stage2Active()) {
            val kTop = min(out.size, STAGE2_TOP_K)
            for (idx in 0 until kTop) {
                val c = out[idx]
                val meta = st.meta[c.word] ?: continue
                val delta = stage2Delta(meta.seq, meta.g)
                if (delta != 0.0) out[idx] = GlideCandidate(c.word, c.lang, c.cost + delta, c.cross)
            }
            out.sortBy { it.cost }
        }

        val seen = HashSet<String>()
        return out.filter { seen.add(it.word) }.take(max)
    }

    private fun stage2Active(): Boolean {
        val p = P
        return p.dtwLocW != 0.0 || p.dtwQuadW != 0.0 || p.dtwShapeW != 0.0 || p.quadLocW != 0.0 || p.s2DirW != 0.0 ||
            p.motorAlignW != 0.0 || p.cornerW != 0.0 || p.salientW != 0.0 || p.endDirW != 0.0 || p.endOverW != 0.0
    }

    /**
     * Stage 1 geometric cost (v1.6.1 dual sharp/motor SHARK2 model + precomputed keyDist/keyD2/segInvL2).
     */
    private fun score(seq: IntArray, m: Int, g: Ctx, miss: Double, limit: Double = Double.MAX_VALUE, rare: Double = 0.0): Double? {
        val p = P
        val K = keyCount
        val px = g.px; val py = g.py; val pathLen = g.pathLen
        val qx = g.qx; val qy = g.qy
        var tLen = 0f
        for (j in 1 until m) tLen += keyDist[seq[j - 1] * K + seq[j]]
        if (pathLen < tLen * 0.38f - 1f) return null
        if (pathLen > tLen * 2.7f + 2.5f) return null
        val start = g.startDist[seq[0]].toDouble()
        val end = g.endDist[seq[m - 1]].toDouble()
        val lenPen = abs(ln(((pathLen + 1f) / (tLen + 1f)).toDouble()))
        val lenTerm = p.lenW * lenPen * (1.0 + p.rareLenW * rare)
        var partial = p.startW * start + p.endW * end + p.missW * miss + lenTerm
        if (partial > limit) return null

        // Sharp skeleton (fast keyDist template) and corner-cut motor template (v1.6.1)
        templateSharpFast(seq, m, tLen, qx, qy)
        templateInto(seq, m, mx, my, CORNER_PULL)
        val locSharp = meanDist(px, py, qx, qy)
        val locMotor = meanDist(px, py, mx, my)
        val loc = min(locSharp, locMotor)
        if (loc > p.locMax) return null
        partial += p.locW * loc
        if (partial > limit) return null

        // ordered alignment via precomputed keyD2 (zero sqrt, single L1 array lookup)
        val keyD2 = g.keyD2
        var prev = dtwA; var cur = dtwB
        val off0 = seq[0] * N; val skipW = p.skipW
        for (i in 0 until N) prev[i] = keyD2[off0 + i].toDouble() + i * skipW
        for (j in 1 until m) {
            val offJ = seq[j] * N
            var run = Double.MAX_VALUE
            for (i in 0 until N) {
                val pv = prev[i]
                if (pv < run) run = pv
                cur[i] = run + keyD2[offJ + i].toDouble()
            }
            val t = prev; prev = cur; cur = t
        }
        var align = Double.MAX_VALUE
        for (i in 0 until N) {
            val v = prev[i] + (N - 1 - i) * skipW
            if (v < align) align = v
        }
        align /= m
        partial += p.alignW * align
        if (partial > limit) return null

        // path deviation from word polyline (precomputed segment vectors + squared-distance fast path)
        val devOk = p.devOk; val devOkSq = devOk * devOk
        var dev = 0.0
        if (m == 1) {
            val kx = kux[seq[0]]; val ky = kuy[seq[0]]
            for (i in 0 until N) {
                val dx = px[i] - kx; val dy = py[i] - ky
                val d2 = dx * dx + dy * dy
                if (d2 > devOkSq) { val ex = sqrt(d2) - devOk; dev += ex * ex }
            }
        } else {
            val nSeg = m - 1
            for (j in 0 until nSeg) {
                val ax = kux[seq[j]]; val ay = kuy[seq[j]]
                val vx = kux[seq[j + 1]] - ax; val vy = kuy[seq[j + 1]] - ay
                val l2 = vx * vx + vy * vy
                segAx[j] = ax; segAy[j] = ay; segVx[j] = vx; segVy[j] = vy
                segInvL2[j] = if (l2 > 1e-8f) 1f / l2 else 0f
            }
            for (i in 0 until N) {
                val x = px[i]; val y = py[i]
                var bestD2 = Float.MAX_VALUE
                for (j in 0 until nSeg) {
                    val ax = segAx[j]; val ay = segAy[j]
                    val vx = segVx[j]; val vy = segVy[j]
                    val invL2 = segInvL2[j]
                    val rx = x - ax; val ry = y - ay
                    val t = if (invL2 == 0f) 0f else ((rx * vx + ry * vy) * invL2).coerceIn(0f, 1f)
                    val ex = rx - t * vx; val ey = ry - t * vy
                    val d2 = ex * ex + ey * ey
                    if (d2 < bestD2) bestD2 = d2
                }
                if (bestD2 > devOkSq) { val ex = sqrt(bestD2) - devOk; dev += ex * ex }
            }
        }
        dev /= N
        partial += p.devW * dev
        if (partial > limit) return null

        val shapeSharp = centroidShape(px, py, qx, qy)
        val shapeMotor = proportionalShape(px, py, mx, my)
        val sharpCost = p.locW * locSharp + p.shapeW * shapeSharp
        val motorCost = p.locW * locMotor + p.shapeW * shapeMotor + p.angleW * heading(px, py, mx, my)
        return partial + min(sharpCost, motorCost) - p.locW * loc
    }

    /**
     * Stage 2 research-backed rescoring delta for top-K candidates.
     */
    private fun stage2Delta(seq: IntArray, g: Ctx): Double {
        val p = P
        val m = seq.size
        val px = g.px; val py = g.py
        var delta = 0.0

        // 1. Multi-pull motor templates + Sakoe-Chiba Banded DTW (location & scale-free shape) + Quadratic Gaussian + Heading
        val needTemplates = p.dtwLocW != 0.0 || p.dtwQuadW != 0.0 || p.dtwShapeW != 0.0 || p.quadLocW != 0.0 ||
            p.s2DirW != 0.0 || p.endDirW != 0.0 || p.motorAlignW != 0.0 || p.salientW != 0.0
        var bestPull = CORNER_PULL
        if (needTemplates) {
            var bestMulti = Double.MAX_VALUE
            var bestEndDir = 0.0
            for (pull in S2_PULLS) {
                templateInto(seq, m, s2Qx, s2Qy, pull)
                var c = 0.0
                if (p.dtwLocW != 0.0) c += p.dtwLocW * bandedDtw(px, py, s2Qx, s2Qy, DTW_BAND, false)
                if (p.dtwQuadW != 0.0) c += p.dtwQuadW * bandedDtw(px, py, s2Qx, s2Qy, DTW_BAND, true)
                if (p.dtwShapeW != 0.0) c += p.dtwShapeW * bandedDtwShape(g.psx, g.psy, s2Qx, s2Qy, DTW_BAND)
                if (p.quadLocW != 0.0) c += p.quadLocW * meanDistSq(px, py, s2Qx, s2Qy)
                if (p.s2DirW != 0.0) c += p.s2DirW * headingFast(g.ptx, g.pty, s2Qx, s2Qy)
                if (c < bestMulti) {
                    bestMulti = c
                    bestPull = pull
                    if (g.hasEndDir && p.endDirW != 0.0) {
                        val vx = s2Qx[N - 1] - s2Qx[N - 6]; val vy = s2Qy[N - 1] - s2Qy[N - 6]
                        val l2 = vx * vx + vy * vy
                        bestEndDir = if (l2 > 0.04f) {
                            val invL = 1f / sqrt(l2)
                            1.0 - (g.endDirX * (vx * invL) + g.endDirY * (vy * invL))
                        } else 0.0
                    }
                }
            }
            delta += bestMulti
            if (p.endDirW != 0.0) delta += p.endDirW * bestEndDir
        }

        // 2. Motor-aligned ordered key alignment with non-collapse penalty (prevents extra letters freeloading)
        if (p.motorAlignW != 0.0 && m >= 2) {
            for (j in 0 until m) {
                val cx = kux[seq[j]]; val cy = kuy[seq[j]]
                if (bestPull > 0f && j > 0 && j < m - 1 && seq[j] != seq[j - 1] && seq[j] != seq[j + 1] && isCutCorner(seq[j - 1], seq[j], seq[j + 1])) {
                    val midX = (kux[seq[j - 1]] + kux[seq[j + 1]]) * 0.5f
                    val midY = (kuy[seq[j - 1]] + kuy[seq[j + 1]]) * 0.5f
                    s2Skx[j] = cx + bestPull * (midX - cx); s2Sky[j] = cy + bestPull * (midY - cy)
                } else {
                    s2Skx[j] = cx; s2Sky[j] = cy
                }
            }
            var prev = s2Prev; var cur = s2Cur
            val skipW = p.skipW
            val collapsePen = p.collapsePen
            val x0 = s2Skx[0]; val y0 = s2Sky[0]
            for (i in 0 until N) {
                val dx = px[i] - x0; val dy = py[i] - y0
                prev[i] = (dx * dx + dy * dy).toDouble() + i * skipW
            }
            for (j in 1 until m) {
                val xj = s2Skx[j]; val yj = s2Sky[j]
                val sameKey = seq[j] == seq[j - 1]
                var runStrict = Double.MAX_VALUE
                for (i in 0 until N) {
                    val dx = px[i] - xj; val dy = py[i] - yj
                    val d2 = (dx * dx + dy * dy).toDouble()
                    val sameIdxCost = prev[i] + (if (sameKey) 0.0 else collapsePen)
                    val bestPrev = if (runStrict < sameIdxCost) runStrict else sameIdxCost
                    cur[i] = bestPrev + d2
                    if (prev[i] < runStrict) runStrict = prev[i]
                }
                val t = prev; prev = cur; cur = t
            }
            var align = Double.MAX_VALUE
            for (i in 0 until N) {
                val v = prev[i] + (N - 1 - i) * skipW
                if (v < align) align = v
            }
            delta += p.motorAlignW * (align / m)
        }

        // 3. Quinn & Zhai (2018) path turning-point -> word key alignment
        if (p.cornerW != 0.0 && g.cornerCount > 0) {
            val cc = g.cornerCount
            val cxArr = g.cornerX; val cyArr = g.cornerY; val csArr = g.cornerSharp
            var cornerPen = 0.0; var wSum = 0.0
            for (c in 0 until cc) {
                val cx = cxArr[c]; val cy = cyArr[c]
                var bestD2 = Float.MAX_VALUE
                for (j in 0 until m) {
                    val kj = seq[j]
                    val dx = cx - kux[kj]; val dy = cy - kuy[kj]
                    val d2 = dx * dx + dy * dy
                    if (d2 < bestD2) bestD2 = d2
                }
                val sh = csArr[c].toDouble()
                wSum += sh
                if (bestD2 > 0.2025f) {
                    val ex = sqrt(bestD2) - 0.45f
                    cornerPen += sh * ex
                }
            }
            if (wSum > 0.0) delta += p.cornerW * (cornerPen / wSum)
        }

        // 4. Bidirectional salient word-corner -> path coverage (catches extra off-path interior keys)
        if (p.salientW != 0.0 && m >= 3) {
            var salPen = 0.0; var salN = 0
            for (j in 1 until m - 1) {
                if (seq[j] == seq[j - 1] || seq[j] == seq[j + 1]) continue
                if (!isCutCorner(seq[j - 1], seq[j], seq[j + 1])) continue
                val cx = kux[seq[j]]; val cy = kuy[seq[j]]
                val midX = (kux[seq[j - 1]] + kux[seq[j + 1]]) * 0.5f
                val midY = (kuy[seq[j - 1]] + kuy[seq[j + 1]]) * 0.5f
                val tx = cx + bestPull * (midX - cx); val ty = cy + bestPull * (midY - cy)
                var bestD2 = Float.MAX_VALUE
                for (i in 0 until N) {
                    val dx = px[i] - tx; val dy = py[i] - ty
                    val d2 = dx * dx + dy * dy
                    if (d2 < bestD2) bestD2 = d2
                }
                if (bestD2 > 0.1225f) { // > 0.35 key units
                    val ex = sqrt(bestD2) - 0.35f
                    salPen += ex * ex
                }
                salN++
            }
            if (salN > 0) delta += p.salientW * (salPen / salN)
        }

        // 5. Endpoint overshoot resilience (helps lift-off overshoot on Russian word endings)
        if (p.endOverW != 0.0 && m >= 2) {
            val lk = seq[m - 1]
            val kx = kux[lk]; val ky = kuy[lk]
            val d0 = dist(px[N - 1], py[N - 1], kx, ky)
            val d1 = dist(px[N - 2], py[N - 2], kx, ky) + 0.06f
            val d2 = dist(px[N - 3], py[N - 3], kx, ky) + 0.14f
            val bestEnd = min(d0, min(d1, d2))
            delta += p.endOverW * (bestEnd - d0) // <= 0 bonus when earlier point was closer to true end key
        }

        return delta
    }

    /** Sakoe-Chiba banded DTW with SHARK2 endpoint weights (linear or Bayesian-Touch quadratic). */
    private fun bandedDtw(px: FloatArray, py: FloatArray, qx: FloatArray, qy: FloatArray, band: Int, quad: Boolean): Double {
        var prev = s2Prev; var cur = s2Cur
        prev.fill(Double.MAX_VALUE)
        val w0 = SHARK_W[0]
        for (j in 0..min(band, N - 1)) {
            val dx = (px[0] - qx[j]).toDouble(); val dy = (py[0] - qy[j]).toDouble()
            val d = (if (quad) dx * dx + dy * dy else sqrt(dx * dx + dy * dy)) * w0
            prev[j] = if (j == 0) d else prev[j - 1] + d
        }
        for (i in 1 until N) {
            val jLo = max(0, i - band)
            val jHi = min(N - 1, i + band)
            if (jLo > 0) cur[jLo - 1] = Double.MAX_VALUE
            val xi = px[i]; val yi = py[i]; val wi = SHARK_W[i]
            for (j in jLo..jHi) {
                val dx = (xi - qx[j]).toDouble(); val dy = (yi - qy[j]).toDouble()
                val d = (if (quad) dx * dx + dy * dy else sqrt(dx * dx + dy * dy)) * wi
                var best = prev[j]
                if (j > jLo && cur[j - 1] < best) best = cur[j - 1]
                if (j > 0 && prev[j - 1] < best) best = prev[j - 1]
                cur[j] = best + d
            }
            if (jHi + 1 < N) cur[jHi + 1] = Double.MAX_VALUE
            val t = prev; prev = cur; cur = t
        }
        return prev[N - 1] / SHARK_W_SUM
    }

    /** Sakoe-Chiba banded DTW on SHARK2 RMS-scale & centroid normalized curves. */
    private fun bandedDtwShape(psx: FloatArray, psy: FloatArray, qx: FloatArray, qy: FloatArray, band: Int): Double {
        var qcx = 0f; var qcy = 0f
        for (i in 0 until N) { qcx += qx[i]; qcy += qy[i] }
        val invN = 1f / N; qcx *= invN; qcy *= invN
        var qVar = 0f
        for (i in 0 until N) { val rx = qx[i] - qcx; val ry = qy[i] - qcy; qVar += rx * rx + ry * ry }
        val invQ = 1f / max(1.0f, sqrt(qVar * invN))
        var prev = s2Prev; var cur = s2Cur
        prev.fill(Double.MAX_VALUE)
        for (j in 0..min(band, N - 1)) {
            val dx = psx[0] - (qx[j] - qcx) * invQ; val dy = psy[0] - (qy[j] - qcy) * invQ
            val d = sqrt((dx * dx + dy * dy).toDouble())
            prev[j] = if (j == 0) d else prev[j - 1] + d
        }
        for (i in 1 until N) {
            val jLo = max(0, i - band)
            val jHi = min(N - 1, i + band)
            if (jLo > 0) cur[jLo - 1] = Double.MAX_VALUE
            val xi = psx[i]; val yi = psy[i]
            for (j in jLo..jHi) {
                val dx = xi - (qx[j] - qcx) * invQ; val dy = yi - (qy[j] - qcy) * invQ
                val d = sqrt((dx * dx + dy * dy).toDouble())
                var best = prev[j]
                if (j > jLo && cur[j - 1] < best) best = cur[j - 1]
                if (j > 0 && prev[j - 1] < best) best = prev[j - 1]
                cur[j] = best + d
            }
            if (jHi + 1 < N) cur[jHi + 1] = Double.MAX_VALUE
            val t = prev; prev = cur; cur = t
        }
        return prev[N - 1] / N
    }

    private fun meanDist(px: FloatArray, py: FloatArray, qx: FloatArray, qy: FloatArray): Double {
        var loc = 0.0
        for (i in 0 until N) {
            val dx = px[i] - qx[i]; val dy = py[i] - qy[i]
            loc += sqrt(dx * dx + dy * dy)
        }
        return loc / N
    }

    private fun meanDistSq(px: FloatArray, py: FloatArray, qx: FloatArray, qy: FloatArray): Double {
        var loc = 0.0
        for (i in 0 until N) {
            val dx = px[i] - qx[i]; val dy = py[i] - qy[i]
            loc += dx * dx + dy * dy
        }
        return loc / N
    }

    private fun centroidShape(px: FloatArray, py: FloatArray, qx: FloatArray, qy: FloatArray): Double {
        var pcx = 0.0; var pcy = 0.0; var qcx = 0.0; var qcy = 0.0
        for (i in 0 until N) { pcx += px[i]; pcy += py[i]; qcx += qx[i]; qcy += qy[i] }
        val inv = 1.0 / N
        pcx *= inv; pcy *= inv; qcx *= inv; qcy *= inv
        var shape = 0.0
        for (i in 0 until N) shape += dist((px[i] - pcx).toFloat(), (py[i] - pcy).toFloat(), (qx[i] - qcx).toFloat(), (qy[i] - qcy).toFloat())
        return shape * inv
    }

    private fun heading(px: FloatArray, py: FloatArray, qx: FloatArray, qy: FloatArray): Double {
        var acc = 0.0
        var n = 0
        for (i in 1 until N - 1) {
            val pdx = px[i + 1] - px[i - 1]; val pdy = py[i + 1] - py[i - 1]
            val qdx = qx[i + 1] - qx[i - 1]; val qdy = qy[i + 1] - qy[i - 1]
            val pl = sqrt(pdx * pdx + pdy * pdy); val ql = sqrt(qdx * qdx + qdy * qdy)
            if (pl < 1e-3f || ql < 1e-3f) continue
            val cos = ((pdx * qdx + pdy * qdy) / (pl * ql)).coerceIn(-1f, 1f)
            acc += 1.0 - cos
            n++
        }
        return if (n == 0) 0.0 else acc / n
    }

    private fun headingFast(ptx: FloatArray, pty: FloatArray, qx: FloatArray, qy: FloatArray): Double {
        var acc = 0.0; var n = 0
        for (i in 2 until N - 2) {
            val vx = qx[i + 2] - qx[i - 2]; val vy = qy[i + 2] - qy[i - 2]
            val l2 = vx * vx + vy * vy
            if (l2 > 1e-6f) {
                val invL = 1f / sqrt(l2)
                acc += 1.0 - (ptx[i] * (vx * invL) + pty[i] * (vy * invL))
                n++
            }
        }
        return if (n == 0) 0.0 else acc / n
    }

    private fun proportionalShape(px: FloatArray, py: FloatArray, qx: FloatArray, qy: FloatArray): Double {
        var pMinX = px[0]; var pMaxX = px[0]; var pMinY = py[0]; var pMaxY = py[0]
        var qMinX = qx[0]; var qMaxX = qx[0]; var qMinY = qy[0]; var qMaxY = qy[0]
        for (i in 1 until N) {
            if (px[i] < pMinX) pMinX = px[i]; if (px[i] > pMaxX) pMaxX = px[i]
            if (py[i] < pMinY) pMinY = py[i]; if (py[i] > pMaxY) pMaxY = py[i]
            if (qx[i] < qMinX) qMinX = qx[i]; if (qx[i] > qMaxX) qMaxX = qx[i]
            if (qy[i] < qMinY) qMinY = qy[i]; if (qy[i] > qMaxY) qMaxY = qy[i]
        }
        val sp = max(pMaxX - pMinX, pMaxY - pMinY).coerceAtLeast(1e-3f)
        val sq = max(qMaxX - qMinX, qMaxY - qMinY).coerceAtLeast(1e-3f)
        var pcx = 0.0; var pcy = 0.0; var qcx = 0.0; var qcy = 0.0
        for (i in 0 until N) {
            pcx += px[i] / sp; pcy += py[i] / sp
            qcx += qx[i] / sq; qcy += qy[i] / sq
        }
        val inv = 1.0 / N
        pcx *= inv; pcy *= inv; qcx *= inv; qcy *= inv
        var shape = 0.0
        for (i in 0 until N) {
            val dx = (px[i] / sp - pcx) - (qx[i] / sq - qcx)
            val dy = (py[i] / sp - pcy) - (qy[i] / sq - qcy)
            shape += sqrt(dx * dx + dy * dy)
        }
        return shape * inv * sq
    }

    private fun isCutCorner(a: Int, b: Int, c: Int): Boolean {
        val ax = kux[b] - kux[a]; val ay = kuy[b] - kuy[a]
        val bx = kux[c] - kux[b]; val by = kuy[c] - kuy[b]
        val la = ax * ax + ay * ay; val lb = bx * bx + by * by
        if (la < 1e-4f || lb < 1e-4f) return false
        val cos = (ax * bx + ay * by) / sqrt(la * lb)
        return cos < 0.80f
    }

    private fun templateSharpFast(seq: IntArray, m: Int, tLen: Float, ox: FloatArray, oy: FloatArray) {
        if (m <= 1 || tLen == 0f) { ox.fill(kux[seq[0]]); oy.fill(kuy[seq[0]]); return }
        val K = keyCount
        val step = tLen / (N - 1)
        var seg = 1; var segStart = 0f
        var segLen = keyDist[seq[0] * K + seq[1]]
        for (i in 0 until N) {
            val t = i * step
            while (seg < m - 1 && segStart + segLen < t) {
                segStart += segLen; seg++
                segLen = keyDist[seq[seg - 1] * K + seq[seg]]
            }
            val f = if (segLen == 0f) 0f else ((t - segStart) / segLen).coerceIn(0f, 1f)
            val ax = kux[seq[seg - 1]]; val ay = kuy[seq[seg - 1]]
            ox[i] = ax + (kux[seq[seg]] - ax) * f; oy[i] = ay + (kuy[seq[seg]] - ay) * f
        }
    }

    private fun templateInto(seq: IntArray, m: Int, ox: FloatArray, oy: FloatArray, pull: Float) {
        if (m <= 1) { ox.fill(kux[seq[0]]); oy.fill(kuy[seq[0]]); return }
        var n = 0
        fun push(x: Float, y: Float) {
            if (n > 0 && dist(skx[n - 1], sky[n - 1], x, y) < 1e-4f) return
            if (n >= skx.size) return
            skx[n] = x; sky[n] = y; n++
        }
        push(kux[seq[0]], kuy[seq[0]])
        for (j in 1 until m - 1) {
            val cx = kux[seq[j]]; val cy = kuy[seq[j]]
            if (pull <= 0f || seq[j] == seq[j - 1] || seq[j] == seq[j + 1] || !isCutCorner(seq[j - 1], seq[j], seq[j + 1])) {
                push(cx, cy)
                continue
            }
            val midX = (kux[seq[j - 1]] + kux[seq[j + 1]]) * 0.5f
            val midY = (kuy[seq[j - 1]] + kuy[seq[j + 1]]) * 0.5f
            push(cx + pull * (midX - cx), cy + pull * (midY - cy))
        }
        push(kux[seq[m - 1]], kuy[seq[m - 1]])
        resampleInto(skx, sky, n, ox, oy)
    }

    private fun resampleInto(x: FloatArray, y: FloatArray, nPts: Int, ox: FloatArray, oy: FloatArray) {
        if (nPts <= 1) { ox.fill(x[0]); oy.fill(y[0]); return }
        var total = 0f
        for (i in 1 until nPts) total += dist(x[i - 1], y[i - 1], x[i], y[i])
        if (total == 0f) { ox.fill(x[0]); oy.fill(y[0]); return }
        val step = total / (N - 1)
        ox[0] = x[0]; oy[0] = y[0]
        var idx = 1
        var acc = 0f
        var cx = x[0]; var cy = y[0]; var i = 1
        while (i < nPts && idx < N) {
            val d = dist(cx, cy, x[i], y[i])
            if (acc + d >= step && d > 0f) {
                val t = (step - acc) / d
                val nx = cx + t * (x[i] - cx); val ny = cy + t * (y[i] - cy)
                ox[idx] = nx; oy[idx] = ny; idx++
                cx = nx; cy = ny; acc = 0f
            } else { acc += d; cx = x[i]; cy = y[i]; i++ }
        }
        while (idx < N) { ox[idx] = x[nPts - 1]; oy[idx] = y[nPts - 1]; idx++ }
    }

    /** tunable weights */
    class Params {
        @JvmField var radius = 1.65f
        @JvmField var radiusHard = 2.35f
        @JvmField var nearOk = 1.0f
        @JvmField var nearMax = 2.05f
        @JvmField var nearTight = 1.45f
        @JvmField var headWords = 150_000
        @JvmField var looseTrigger = 2.9
        @JvmField var missMax = 1.8
        @JvmField var locMax = 1.85
        @JvmField var skipW = 0.02
        @JvmField var devOk = 0.107f
        @JvmField var locW = 2.16
        @JvmField var alignW = 1.08
        @JvmField var devW = 10.16
        @JvmField var startW = 1.34
        @JvmField var endW = 1.85
        @JvmField var missW = 0.56
        @JvmField var lenW = 0.25
        @JvmField var freqW = 2.8
        @JvmField var shapeW = 0.86
        @JvmField var angleW = 0.16
        @JvmField var startSoftW = 0.85
        @JvmField var endSoftW = 1.05
        @JvmField var dwellBoost = 0.28
        @JvmField var rareW = 1.40
        @JvmField var rareLenW = 0.57

        // Stage 2 rich rescorer weights (0.0 = disabled)
        @JvmField var dtwLocW = 1.35
        @JvmField var dtwQuadW = 0.65
        @JvmField var dtwShapeW = 0.65
        @JvmField var quadLocW = 0.35
        @JvmField var s2DirW = 0.50
        @JvmField var motorAlignW = 0.50
        @JvmField var collapsePen = 0.35
        @JvmField var cornerW = 0.25
        @JvmField var salientW = 0.25
        @JvmField var endDirW = 0.35
        @JvmField var endOverW = 0.25
    }

    companion object {
        const val N = 40
        const val CHUNK = 512
        private const val MAX_LONG_WORD_SCAN = 4000
        private const val RARE_PASS_MIN_BEST_COST = 0.4
        private const val LONG_WORD_CHUNK = 64
        const val BOOST_SLACK = 4.0
        @JvmField var P = Params()
        const val CTX_W = 1.0
        const val CTX_TRI_W = 0.75
        const val CROSS_PENALTY = 0.45
        private const val LONG_WORD_RARE_PENALTY_SCALE = 0.35
        private const val MIN_PATH_PROGRESS_FRACTION = 0.55f
        private const val CORNER_PULL = 0.28f
        private const val STAGE2_TOP_K = 32
        private const val DTW_BAND = 5
        private val S2_PULLS = floatArrayOf(0f, 0.16f, 0.30f, 0.44f)
        // SHARK2 endpoint importance weights (Kristensson & Zhai, UIST 2004): higher precision at start/end
        private val SHARK_W = DoubleArray(N) { i -> if (i < 5 || i >= N - 5) 1.35 else 1.0 }
        private val SHARK_W_SUM = SHARK_W.sum()

        fun segDist(x: Float, y: Float, ax: Float, ay: Float, bx: Float, by: Float): Float {
            val vx = bx - ax; val vy = by - ay; val l2 = vx * vx + vy * vy
            val t = if (l2 == 0f) 0f else (((x - ax) * vx + (y - ay) * vy) / l2).coerceIn(0f, 1f)
            return dist(x, y, ax + t * vx, ay + t * vy)
        }
        fun dist(ax: Float, ay: Float, bx: Float, by: Float): Float { val dx = ax - bx; val dy = ay - by; return sqrt(dx * dx + dy * dy) }
        fun length(x: FloatArray, y: FloatArray): Float { var l = 0f; for (i in 1 until x.size) l += dist(x[i - 1], y[i - 1], x[i], y[i]); return l }

        fun resample(x: FloatArray, y: FloatArray, n: Int): Pair<FloatArray, FloatArray> {
            val ox = FloatArray(n); val oy = FloatArray(n)
            val total = length(x, y)
            if (x.size == 1 || total == 0f) { ox.fill(x[0]); oy.fill(y[0]); return ox to oy }
            val step = total / (n - 1)
            ox[0] = x[0]; oy[0] = y[0]
            var idx = 1; var acc = 0f
            var cx = x[0]; var cy = y[0]; var i = 1
            while (i < x.size && idx < n) {
                val d = dist(cx, cy, x[i], y[i])
                if (acc + d >= step && d > 0f) {
                    val t = (step - acc) / d
                    val nx = cx + t * (x[i] - cx); val ny = cy + t * (y[i] - cy)
                    ox[idx] = nx; oy[idx] = ny; idx++
                    cx = nx; cy = ny; acc = 0f
                } else { acc += d; cx = x[i]; cy = y[i]; i++ }
            }
            while (idx < n) { ox[idx] = x.last(); oy[idx] = y.last(); idx++ }
            return ox to oy
        }
    }
}

private const val SKIP_HEAD = 150000

private const val MID_NEAR = 2.0f
