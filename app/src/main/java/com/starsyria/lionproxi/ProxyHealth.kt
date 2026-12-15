package com.starsyria.lionproxi

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/**
 * محرّك الفحص والانتقاء والتنظيف التلقائي لبروكسيات Lion Proxi.
 *
 * 1) كل فحص — فردي أو جماعي أو فحص صحة دوري — يُحدّث عدّاد إخفاقات متتالية لكل بروكسي،
 *    وأول نجاح يصفّر العدّاد. (فردي وجماعي يُحسبان في نفس العدّاد، بنفس الحد.)
 * 2) [sweep] يحذف تلقائياً: ما انتهت صلاحيته الزمنية، وما بلغ حد الإخفاقات ([AppSettings.failLimit]).
 * 3) [autoSelect] يفحص كل البروكسيات القابلة للاستخدام على التوازي ويختار الأسرع العامل ويجعله النشط.
 *
 * كل الدوال هنا آمنة للنداء من واجهة أو خدمة؛ التحديثات تُكتب على التسلسل بعد انتهاء الفحص
 * حتى لا يتضارب مخزن البروكسيات، والحذف لا يحدث أبداً في منتصف اتصال قائم (يحدث قبل الاتصال أو بعد فحص).
 */
object ProxyHealth {
    const val DEFAULT_PARALLEL = 4
    const val MAX_PARALLEL = 8

    data class Outcome(val id: String, val name: String, val ok: Boolean, val ms: Long, val message: String)

    data class BatchResult(
        val tested: Int,
        val ok: Int,
        val failed: Int,
        val bestId: String?,
        val bestName: String?,
        val bestMs: Long,
        val removed: Int,
        val elapsedMs: Long,
    ) {
        val summary: String
            get() = buildString {
                append("فُحص $tested • نجح $ok • فشل $failed")
                if (bestName != null) append(" • الأسرع: $bestName (${bestMs}ms)")
                if (removed > 0) append(" • حُذف $removed تلقائياً")
            }
    }

    data class SweepReport(val expired: List<ProxyProfile>, val failing: List<ProxyProfile>) {
        val removed: List<ProxyProfile> get() = expired + failing
        val count: Int get() = expired.size + failing.size

        val summary: String
            get() = when {
                count == 0 -> "لا شيء للحذف — كل البروكسيات صالحة"
                expired.isNotEmpty() && failing.isNotEmpty() ->
                    "حُذف ${expired.size} منتهي الصلاحية و${failing.size} فاشل"
                expired.isNotEmpty() -> "حُذف ${expired.size} بروكسي منتهي الصلاحية"
                else -> "حُذف ${failing.size} بروكسي فاشل"
            }
    }

    /** جارٍ فحص الآن (تُستعمل لعرض شريط تقدّم في الواجهة). */
    val running = MutableStateFlow(false)

    /** (تم فحصه، الإجمالي) */
    val progress = MutableStateFlow(0 to 0)

    val lastSweep = MutableStateFlow<SweepReport?>(null)
    val lastBatch = MutableStateFlow<BatchResult?>(null)
    val lastBest = MutableStateFlow<Outcome?>(null)

    private fun now(): Long = System.currentTimeMillis()

    // ------------------------------------------------------------------ قواعد القرار (دوال نقية)

    object Rules {
        /** منتهي الصلاحية: تاريخ معروف ومضى. */
        fun isExpired(expiry: Long, nowTs: Long): Boolean = expiry > 0L && expiry <= nowTs

        /** بلغ حد الإخفاقات المتتالية (الحد بين 2 و10). */
        fun isFailing(fails: Int, limit: Int): Boolean = fails >= limit.coerceIn(2, 10)

        /** صالح للاستخدام الآن (غير منتهٍ). */
        fun isUsable(p: ProxyProfile, nowTs: Long): Boolean = !isExpired(p.expiry, nowTs)

        /** هل يجب حذفه تلقائياً حسب إعدادات المستخدم؟ */
        fun shouldAutoRemove(p: ProxyProfile, s: AppSettings, nowTs: Long): Boolean {
            if (!s.autoPurge) return false
            if (s.purgeExpired && isExpired(p.expiry, nowTs)) return true
            return s.purgeFailed && isFailing(p.fails, s.failLimitSafe)
        }

        /** الأسرع بين الناجحين (ms غير معروفة تُرتَّب أخيراً). */
        fun fastest(outcomes: List<Outcome>): Outcome? =
            outcomes.filter { it.ok }.minByOrNull { if (it.ms > 0) it.ms else Long.MAX_VALUE }

        /** ترتيب المرشّحين للانتقاء: الأسرع المعروف أولاً ثم غير المفحوص. */
        fun candidatesOrder(list: List<ProxyProfile>): List<ProxyProfile> =
            list.sortedWith(compareBy({ it.lastMs <= 0L }, { if (it.lastMs > 0) it.lastMs else Long.MAX_VALUE }))
    }

    // ------------------------------------------------------------------ تسجيل نتيجة فحص

    /** يسجّل نتيجة فحص (نجاح يصفّر العدّاد، إخفاق يزيده) دون حذف فوري. */
    fun note(p: ProxyProfile, ok: Boolean, ms: Long) {
        applyList(listOf(Outcome(p.id, p.name, ok, ms, "")))
    }

    private fun applyList(outcomes: List<Outcome>) {
        if (outcomes.isEmpty()) return
        val t = now()
        val byId = outcomes.associateBy { it.id }
        Store.mutateAll { p ->
            val o = byId[p.id] ?: return@mutateAll p
            if (o.ok) p.copy(fails = 0, lastMs = if (o.ms > 0) o.ms else p.lastMs, lastTest = t)
            else p.copy(fails = p.fails + 1, lastMs = -1L, lastTest = t)
        }
        VpnState.latency.update { map -> map + outcomes.associate { it.id to (if (it.ok) it.ms else -1L) } }
    }

    // ------------------------------------------------------------------ اختبار فردي

    private suspend fun runTest(p: ProxyProfile): Outcome = withContext(Dispatchers.IO) {
        val r = ProxyTester.test(p)
        Outcome(p.id, p.name, r.ok, r.ms, r.message)
    }

    /**
     * زر «فحص» لبروكسي واحد: شبكة + تحديث العدّاد + سجل.
     * إن بلغ البروكسي حد الإخفاقات (أو كان منتهي الصلاحية) يُحذف تلقائياً فوراً عند تفعيل الحذف التلقائي.
     */
    suspend fun testOne(p: ProxyProfile): Outcome {
        val o = runTest(p)
        applyList(listOf(o))
        AppLog.add("فحص فردي ${o.name}: ${o.message}")
        lastBest.value = if (o.ok) o else lastBest.value
        val s = Store.settings.value
        val current = Store.profiles.value.firstOrNull { it.id == p.id }
        if (current != null && Rules.shouldAutoRemove(current, s, now())) {
            val rep = sweep("بعد الفحص الفردي")
            return o.copy(message = "${o.message} — حُذف تلقائياً (${rep.summary})")
        }
        return o
    }

    // ------------------------------------------------------------------ اختبار جماعي

    private suspend fun runParallel(list: List<ProxyProfile>, parallel: Int): List<Outcome> = coroutineScope {
        val gate = Semaphore(parallel.coerceIn(1, MAX_PARALLEL))
        val done = AtomicInteger(0)
        val out = Collections.synchronizedList(mutableListOf<Outcome>())
        progress.value = 0 to list.size
        val jobs = list.map { p ->
            launch {
                gate.withPermit {
                    out.add(runTest(p))
                    progress.value = done.incrementAndGet() to list.size
                }
            }
        }
        jobs.forEach { it.join() }
        out.toList()
    }

    /** «فحص الكل»: يفحص كل البروكسيات على التوازي، ثم يحذف تلقائياً ما يستحق الحذف. */
    suspend fun testAll(
        targets: List<ProxyProfile> = Store.profiles.value,
        parallel: Int = DEFAULT_PARALLEL,
        purge: Boolean = true,
    ): BatchResult {
        val list = targets.distinctBy { it.id }
        if (list.isEmpty()) return BatchResult(0, 0, 0, null, null, -1L, 0, 0L)
        val t0 = now()
        running.value = true
        val outcomes = try {
            runParallel(list, parallel)
        } finally {
            running.value = false
        }
        applyList(outcomes)
        val best = Rules.fastest(outcomes)
        val removed = if (purge) sweep("بعد الفحص الجماعي").count else 0
        val res = BatchResult(
            tested = list.size,
            ok = outcomes.count { it.ok },
            failed = outcomes.count { !it.ok },
            bestId = best?.id,
            bestName = best?.name,
            bestMs = best?.ms ?: -1L,
            removed = removed,
            elapsedMs = now() - t0,
        )
        lastBatch.value = res
        if (best != null) lastBest.value = best
        progress.value = list.size to list.size
        AppLog.add("فحص جماعي: ${res.summary}")
        return res
    }

    // ------------------------------------------------------------------ الانتقاء التلقائي

    /**
     * يفحص المرشّحين (الأسرع المعروف أولاً، بحد [limit]) ويجعل الأسرع العامل هو البروكسي النشط.
     * يُستدعى قبل كل اتصال عند تفعيل خيار الانتقاء التلقائي.
     */
    suspend fun autoSelect(
        targets: List<ProxyProfile>? = null,
        parallel: Int = DEFAULT_PARALLEL,
        limit: Int = 24,
    ): BatchResult {
        val nowTs = now()
        val pool = (targets ?: Store.profiles.value).filter { Rules.isUsable(it, nowTs) }
        val list = Rules.candidatesOrder(pool).take(limit.coerceAtLeast(1))
        if (list.isEmpty()) return BatchResult(0, 0, 0, null, null, -1L, 0, 0L)
        val res = testAll(list, parallel = parallel + 2, purge = true)
        val best = res.bestId?.let { id -> Store.profiles.value.firstOrNull { it.id == id } }
        if (best != null) {
            Store.setActive(best.id)
            lastBest.value = Outcome(best.id, best.name, true, res.bestMs, "الانتقاء التلقائي")
            AppLog.add("🎯 الانتقاء التلقائي: ${best.name} — ${res.bestMs}ms (من ${res.tested} مرشّح)")
        } else {
            AppLog.add("🎯 الانتقاء التلقائي: لا بروكسي عامل من ${res.tested} مرشّح")
        }
        return res
    }

    // ------------------------------------------------------------------ الحذف التلقائي (التنظيف)

    /** يمسح القائمة ويحذف ما انتهى أو بلغ حد الإخفاقات حسب إعدادات المستخدم. */
    suspend fun sweep(reason: String = "تلقائي", nowTs: Long = now()): SweepReport =
        withContext(Dispatchers.IO) {
            val s = Store.settings.value
            val list = Store.profiles.value
            if (list.isEmpty()) {
                val empty = SweepReport(emptyList(), emptyList())
                lastSweep.value = empty
                return@withContext empty
            }
            val expired = if (s.autoPurge && s.purgeExpired) {
                list.filter { Rules.isExpired(it.expiry, nowTs) }
            } else {
                emptyList()
            }
            val failing = if (s.autoPurge && s.purgeFailed) {
                list.filter { !Rules.isExpired(it.expiry, nowTs) && Rules.isFailing(it.fails, s.failLimitSafe) }
            } else {
                emptyList()
            }
            val rep = SweepReport(expired, failing)
            if (rep.count > 0) {
                Store.deleteProfiles(rep.removed.map { it.id })
                AppLog.add("🧹 حذف $reason: ${rep.count} بروكسي (منتهي ${expired.size} • فاشل ${failing.size})")
            }
            lastSweep.value = rep
            rep
        }

    /** حذف يدوي لكل المنتهية (يتجاهل مفاتيح التشغيل لأن المستخدم طلبه صراحةً). */
    suspend fun purgeExpiredNow(nowTs: Long = now()): List<ProxyProfile> = withContext(Dispatchers.IO) {
        val list = Store.profiles.value.filter { Rules.isExpired(it.expiry, nowTs) }
        if (list.isNotEmpty()) {
            Store.deleteProfiles(list.map { it.id })
            AppLog.add("🧹 حذف يدوي للمنتهية: ${list.size}")
        }
        list
    }

    /** حذف يدوي لكل من بلغ حد الإخفاقات. */
    suspend fun purgeFailingNow(): List<ProxyProfile> = withContext(Dispatchers.IO) {
        val limit = Store.settings.value.failLimitSafe
        val list = Store.profiles.value.filter { Rules.isFailing(it.fails, limit) }
        if (list.isNotEmpty()) {
            Store.deleteProfiles(list.map { it.id })
            AppLog.add("🧹 حذف يدوي للفاشلة: ${list.size} (الحد $limit)")
        }
        list
    }
}
