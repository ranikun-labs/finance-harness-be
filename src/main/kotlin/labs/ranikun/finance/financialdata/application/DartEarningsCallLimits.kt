package labs.ranikun.finance.financialdata.application

import labs.ranikun.finance.financialdata.domain.DartComparisonStatus
import labs.ranikun.finance.financialdata.domain.DartReportPeriod
import labs.ranikun.finance.financialdata.domain.DartToolStatus
import labs.ranikun.finance.financialdata.domain.FsBasis
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.max

/**
 * 결과 캐시 키. basis를 넣는 이유: 연결과 별도는 DART에서 다른 재무제표를 읽으므로 같은 키면 수치가 섞인다.
 * 해석 포트는 결정적이라 키 입력이 아니다(2단계에서 모델이 바뀌면 모델 버전을 추가한다).
 */
data class DartEarningsCacheKey(
    val stockCode: String,
    val bsnsYear: Int,
    val period: DartReportPeriod,
    val basis: FsBasis,
)

/**
 * 프로세스 메모리 결과 캐시. TTL과 항목 상한을 둔다. 재시작하면 비워진다(계약 "호출 제한과 캐시"의 한계).
 * 동기화는 메서드 단위 잠금이다. 잠금 안에서는 DART를 호출하지 않는다.
 */
class DartEarningsResultCache(
    private val ttl: Duration,
    private val maxEntries: Int,
    private val clock: Clock,
) {
    private class Entry(val value: DartEarningsQueryResult, val expiresAt: Instant)

    private val entries = object : LinkedHashMap<DartEarningsCacheKey, Entry>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<DartEarningsCacheKey, Entry>?): Boolean =
            size > maxEntries
    }

    init {
        require(maxEntries > 0) { "캐시 상한은 1 이상이어야 한다" }
        require(!ttl.isZero && !ttl.isNegative) { "캐시 TTL은 양수여야 한다" }
    }

    @Synchronized
    fun get(key: DartEarningsCacheKey): DartEarningsQueryResult? {
        val entry = entries[key] ?: return null
        if (!clock.instant().isBefore(entry.expiresAt)) {
            entries.remove(key)
            return null
        }
        return entry.value
    }

    @Synchronized
    fun put(key: DartEarningsCacheKey, value: DartEarningsQueryResult) {
        entries[key] = Entry(value, clock.instant().plus(ttl))
    }
}

/**
 * 사용자별 DART 호출 제한. 분당은 최근 60초 슬라이딩 창, 하루는 한국 표준시 달력 날짜 창이다.
 * 거부된 호출은 기록하지 않는다. 판정과 기록은 한 잠금 안에서 해서 동시 요청도 한도를 넘지 않는다.
 * 추적 사용자 수에 상한을 둔다. 상한을 넘으면 비어 있는 기록을 먼저 지우고, 그래도 넘치면 fail-closed로 거부한다.
 */
class DartEarningsRateLimiter(
    private val perMinute: Int,
    private val perDay: Int,
    private val clock: Clock,
    private val zone: ZoneId = SEOUL,
    private val maxTrackedUsers: Int = DEFAULT_MAX_TRACKED_USERS,
) {
    private class UserWindow {
        val minuteHits = ArrayDeque<Instant>()
        var day: LocalDate? = null
        var dayCount = 0
    }

    private val users = HashMap<String, UserWindow>()

    init {
        require(perMinute > 0 && perDay > 0) { "호출 제한은 양수여야 한다" }
        require(maxTrackedUsers > 0) { "추적 사용자 상한은 1 이상이어야 한다" }
    }

    /** 허용이면 null. 거부면 Retry-After에 쓸 초(최소 1)를 돌려준다. */
    @Synchronized
    fun tryAcquire(userId: String): Long? {
        val now = clock.instant()
        val today = LocalDate.ofInstant(now, zone)
        val window = users[userId] ?: run {
            if (users.size >= maxTrackedUsers) sweep(now, today)
            if (users.size >= maxTrackedUsers) return FALLBACK_RETRY_SECONDS
            UserWindow().also { users[userId] = it }
        }
        window.pruneMinute(now)
        if (window.minuteHits.size >= perMinute) {
            return secondsUntil(window.minuteHits.first().plus(MINUTE), now)
        }
        if (window.day != today) {
            window.day = today
            window.dayCount = 0
        }
        if (window.dayCount >= perDay) {
            return secondsUntil(today.plusDays(1).atStartOfDay(zone).toInstant(), now)
        }
        window.minuteHits.addLast(now)
        window.dayCount++
        return null
    }

    private fun UserWindow.pruneMinute(now: Instant) {
        while (minuteHits.isNotEmpty() && !minuteHits.first().plus(MINUTE).isAfter(now)) {
            minuteHits.removeFirst()
        }
    }

    private fun sweep(now: Instant, today: LocalDate) {
        users.values.forEach { it.pruneMinute(now) }
        users.entries.removeIf { (_, window) -> window.minuteHits.isEmpty() && window.day != today }
    }

    private fun secondsUntil(target: Instant, now: Instant): Long {
        val millis = Duration.between(now, target).toMillis()
        return max(1L, (millis + 999L) / 1000L)
    }

    companion object {
        val SEOUL: ZoneId = ZoneId.of("Asia/Seoul")
        const val DEFAULT_MAX_TRACKED_USERS = 10_000
        const val FALLBACK_RETRY_SECONDS = 60L
        private val MINUTE: Duration = Duration.ofMinutes(1)
    }
}

/** 호출 제한 초과. 메시지에 사용자 ID나 키를 넣지 않는다. */
class DartEarningsRateLimitExceeded(val retryAfterSeconds: Long) : RuntimeException("DART 조회 호출 제한 초과")

/**
 * 캐시 → 호출 제한 → single-flight 순서로 DART 호출을 감싼다.
 * - 데이터 소스 미설정이면 캐시·호출 제한 없이 서비스를 그대로 호출한다(DART를 부르지 않으므로).
 * - 같은 키가 진행 중이면 DART를 다시 부르지 않고 그 결과를 함께 쓴다.
 */
class DartEarningsQueryGuard(
    private val service: DartEarningsQueryService,
    private val dataSourceConfigured: Boolean,
    private val cache: DartEarningsResultCache,
    private val limiter: DartEarningsRateLimiter,
) {
    private val inFlight = java.util.concurrent.ConcurrentHashMap<DartEarningsCacheKey, java.util.concurrent.CompletableFuture<DartEarningsQueryResult>>()

    fun query(
        userId: String,
        stockCode: String,
        bsnsYear: Int,
        period: DartReportPeriod,
        basis: FsBasis,
    ): DartEarningsQueryResult {
        if (!dataSourceConfigured) return service.query(stockCode, bsnsYear, period, basis)

        val key = DartEarningsCacheKey(stockCode, bsnsYear, period, basis)
        cache.get(key)?.let { return it }
        limiter.tryAcquire(userId)?.let { throw DartEarningsRateLimitExceeded(it) }

        val mine = java.util.concurrent.CompletableFuture<DartEarningsQueryResult>()
        val leader = inFlight.putIfAbsent(key, mine)
        if (leader != null) {
            return try {
                leader.join()
            } catch (e: java.util.concurrent.CompletionException) {
                throw e.cause ?: e
            }
        }
        try {
            // 리더가 되기 전에 다른 요청이 캐시를 채웠을 수 있으므로 한 번 더 본다.
            val result = cache.get(key) ?: service.query(stockCode, bsnsYear, period, basis).also { fresh ->
                // 캐시는 inFlight 제거보다 먼저 채운다. 그래야 제거 뒤 들어온 요청이 반드시 캐시를 본다.
                if (fresh.isCacheable()) cache.put(key, fresh)
            }
            mine.complete(result)
            return result
        } catch (e: Throwable) {
            mine.completeExceptionally(e)
            throw e
        } finally {
            inFlight.remove(key, mine)
        }
    }

    private fun DartEarningsQueryResult.isCacheable(): Boolean {
        val analysis = analysis ?: return false
        if (analysis.status != DartToolStatus.OK && analysis.status != DartToolStatus.PARTIAL) return false
        // 계약 8.1: 비교가 FAILED·SKIPPED_*이면 캐시하지 않는다. 해당 없음(NOT_APPLICABLE)은 정상 결과다.
        val comparisons = analysis.comparisons ?: return false
        return listOf(comparisons.previousQuarter, comparisons.priorYear).all {
            it == DartComparisonStatus.COMPUTED || it == DartComparisonStatus.NOT_APPLICABLE
        }
    }
}
