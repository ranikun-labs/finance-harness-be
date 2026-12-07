package labs.ranikun.finance.financialdata

import labs.ranikun.finance.financialdata.adapter.DeterministicEarningsInterpretationAdapter
import labs.ranikun.finance.financialdata.application.DartEarningsCacheKey
import labs.ranikun.finance.financialdata.application.DartEarningsQueryGuard
import labs.ranikun.finance.financialdata.application.DartEarningsQueryResult
import labs.ranikun.finance.financialdata.application.DartEarningsQueryService
import labs.ranikun.finance.financialdata.application.DartEarningsRateLimitExceeded
import labs.ranikun.finance.financialdata.application.DartEarningsRateLimiter
import labs.ranikun.finance.financialdata.application.DartEarningsResultCache
import labs.ranikun.finance.financialdata.application.DartStatementsGateway
import labs.ranikun.finance.financialdata.application.EarningsInterpretation
import labs.ranikun.finance.financialdata.application.EarningsInterpretationStatus
import labs.ranikun.finance.financialdata.application.EarningsQueryStatus
import labs.ranikun.finance.financialdata.domain.DartReportPeriod
import labs.ranikun.finance.financialdata.domain.DartStatementsResult
import labs.ranikun.finance.financialdata.domain.DartToolStatus
import labs.ranikun.finance.financialdata.domain.FsBasis
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** 첫 호출만 release 신호까지 막는 게이트웨이. 단일 진행(single-flight) 검증용. */
class FirstCallBlockingGateway(
    private val inner: CountingDartGateway,
    private val entered: CountDownLatch,
    private val release: CountDownLatch,
) : DartStatementsGateway {
    private val calls = AtomicInteger(0)

    override fun fetchStatements(corpCode: String, bsnsYear: Int, reprtCode: String, fsDiv: String): DartStatementsResult {
        if (calls.incrementAndGet() == 1) {
            entered.countDown()
            release.await(10, TimeUnit.SECONDS)
        }
        return inner.fetchStatements(corpCode, bsnsYear, reprtCode, fsDiv)
    }
}

/** 테스트용 조절 가능한 시계. */
class MutableClock(var now: Instant, private val zone: ZoneId = ZoneId.of("UTC")) : Clock() {
    override fun getZone(): ZoneId = zone
    override fun withZone(zone: ZoneId): Clock = this
    override fun instant(): Instant = now
    fun advance(d: Duration) {
        now = now.plus(d)
    }
}

/**
 * DART 호출량 보호(RPL-331) 고정. 합성 fixture만 쓰며 실제 DART·키를 쓰지 않는다.
 * 기준 시각 2026-12-07T00:00Z = 한국 시간 09:00.
 */
class DartEarningsCallLimitTests {

    private val start: Instant = Instant.parse("2026-12-07T00:00:00Z")
    private val key = DartEarningsCacheKey("900001", 2025, DartReportPeriod.Q3, FsBasis.CONSOLIDATED)

    private fun guard(
        gateway: CountingDartGateway,
        clock: MutableClock,
        configured: Boolean = true,
        perMinute: Int = 5,
        perDay: Int = 30,
    ): DartEarningsQueryGuard {
        val service = DartEarningsQueryService(
            DartEarningsFixtures.tool(gateway),
            configured,
            DeterministicEarningsInterpretationAdapter(),
        )
        return DartEarningsQueryGuard(
            service = service,
            dataSourceConfigured = configured,
            cache = DartEarningsResultCache(Duration.ofHours(24), 500, clock),
            limiter = DartEarningsRateLimiter(perMinute, perDay, clock),
        )
    }

    private fun query(
        guard: DartEarningsQueryGuard,
        user: String = "user-a",
        year: Int = 2025,
        period: DartReportPeriod = DartReportPeriod.Q3,
        basis: FsBasis = FsBasis.CONSOLIDATED,
    ) = guard.query(user, "900001", year, period, basis)

    @Test
    fun `같은 키 반복 요청은 DART를 한 번만 호출한다`() {
        val gateway = CountingDartGateway(DartEarningsFixtures.okReplies())
        val clock = MutableClock(start)
        val guard = guard(gateway, clock)

        val first = query(guard)
        val callsAfterFirst = gateway.calls
        val second = query(guard, user = "user-b")

        assertThat(first.status).isEqualTo(EarningsQueryStatus.OK)
        assertThat(second.status).isEqualTo(EarningsQueryStatus.OK)
        assertThat(callsAfterFirst).isEqualTo(3) // 당기 + 직전 분기 + 전년 동기
        assertThat(gateway.calls).isEqualTo(callsAfterFirst)
    }

    @Test
    fun `분당 6번째 요청은 거부되고 DART 호출 수가 늘지 않는다`() {
        val gateway = CountingDartGateway(emptyMap())
        val clock = MutableClock(start)
        val guard = guard(gateway, clock)
        // 연도를 바꿔 캐시를 피한다. NO_DATA는 캐시하지 않으므로 매번 DART를 부른다.
        for (year in 2015..2019) query(guard, year = year)
        val callsBefore = gateway.calls

        assertThatThrownBy { query(guard, year = 2020) }
            .isInstanceOf(DartEarningsRateLimitExceeded::class.java)
        assertThat(gateway.calls).isEqualTo(callsBefore)
    }

    @Test
    fun `분 창은 슬라이딩으로 줄어들어 60초가 지나면 다시 허용된다`() {
        val gateway = CountingDartGateway(emptyMap())
        val clock = MutableClock(start)
        val guard = guard(gateway, clock)
        for (year in 2015..2019) query(guard, year = year)

        clock.advance(Duration.ofSeconds(59))
        val rejected = runCatching { query(guard, year = 2020) }.exceptionOrNull()
        assertThat(rejected).isInstanceOf(DartEarningsRateLimitExceeded::class.java)
        assertThat((rejected as DartEarningsRateLimitExceeded).retryAfterSeconds).isEqualTo(1L)

        clock.advance(Duration.ofSeconds(1)) // 가장 오래된 호출로부터 정확히 60초
        assertThat(query(guard, year = 2020).status).isEqualTo(EarningsQueryStatus.NO_DATA)
    }

    @Test
    fun `하루 31번째 요청은 다음 한국 자정까지 거부되고 자정이 지나면 다시 허용된다`() {
        val gateway = CountingDartGateway(emptyMap())
        val clock = MutableClock(start)
        val guard = guard(gateway, clock)
        // 분당 한도를 피하려고 61초 간격으로 30회 호출한다(같은 한국 날짜 안).
        for (year in 2015..2044) {
            query(guard, year = year)
            clock.advance(Duration.ofSeconds(61))
        }
        val callsBefore = gateway.calls

        // 현재 00:30:30Z. 다음 한국 자정(2026-12-08T00:00+09:00 = 2026-12-07T15:00Z)까지 52170초.
        val rejected = runCatching { query(guard, year = 2050) }.exceptionOrNull()
        assertThat(rejected).isInstanceOf(DartEarningsRateLimitExceeded::class.java)
        assertThat((rejected as DartEarningsRateLimitExceeded).retryAfterSeconds).isEqualTo(52170L)
        assertThat(gateway.calls).isEqualTo(callsBefore)

        clock.now = Instant.parse("2026-12-07T14:59:59Z")
        assertThat(runCatching { query(guard, year = 2050) }.exceptionOrNull())
            .isInstanceOf(DartEarningsRateLimitExceeded::class.java)

        clock.now = Instant.parse("2026-12-07T15:00:00Z") // 한국 자정
        assertThat(query(guard, year = 2050).status).isEqualTo(EarningsQueryStatus.NO_DATA)
    }

    @Test
    fun `사용자마다 호출 제한 카운터가 분리된다`() {
        val gateway = CountingDartGateway(emptyMap())
        val clock = MutableClock(start)
        val guard = guard(gateway, clock)
        for (year in 2015..2019) query(guard, user = "user-a", year = year)

        assertThatThrownBy { query(guard, user = "user-a", year = 2020) }
            .isInstanceOf(DartEarningsRateLimitExceeded::class.java)
        assertThat(query(guard, user = "user-b", year = 2020).status).isEqualTo(EarningsQueryStatus.NO_DATA)
    }

    @Test
    fun `오류 결과는 캐시하지 않아 같은 요청이 다시 DART를 호출한다`() {
        val gateway = CountingDartGateway(emptyMap())
        val clock = MutableClock(start)
        val guard = guard(gateway, clock)

        query(guard, year = 2025)
        query(guard, year = 2025)

        assertThat(gateway.calls).isEqualTo(2)
    }

    @Test
    fun `직전 분기 조회가 실패한 PARTIAL 결과는 캐시하지 않는다`() {
        val replies = DartEarningsFixtures.okReplies().toMutableMap()
        replies["2025|11012"] = DartStatementsResult.Failed(DartToolStatus.UPSTREAM_ERROR)
        val gateway = CountingDartGateway(replies)
        val clock = MutableClock(start)
        val guard = guard(gateway, clock)

        query(guard)
        val callsAfterFirst = gateway.calls
        query(guard)

        assertThat(gateway.calls).isGreaterThan(callsAfterFirst)
    }

    @Test
    fun `데이터 소스 미설정이면 캐시와 호출 제한을 쓰지 않는다`() {
        val gateway = CountingDartGateway(DartEarningsFixtures.okReplies())
        val clock = MutableClock(start)
        val guard = guard(gateway, clock, configured = false, perMinute = 1)

        repeat(10) {
            assertThat(query(guard).status).isEqualTo(EarningsQueryStatus.DATA_SOURCE_NOT_CONFIGURED)
        }
        assertThat(gateway.calls).isEqualTo(0)
    }

    @Test
    fun `캐시 TTL 24시간이 지나면 다시 DART를 호출한다`() {
        val gateway = CountingDartGateway(DartEarningsFixtures.okReplies())
        val clock = MutableClock(start)
        val guard = guard(gateway, clock)

        query(guard)
        val callsAfterFirst = gateway.calls
        clock.advance(Duration.ofHours(24).minusSeconds(1))
        query(guard)
        assertThat(gateway.calls).isEqualTo(callsAfterFirst)

        clock.advance(Duration.ofSeconds(1))
        query(guard)
        assertThat(gateway.calls).isEqualTo(callsAfterFirst * 2)
    }

    @Test
    fun `캐시 상한을 넘으면 가장 오래 안 쓴 항목부터 버린다`() {
        val clock = MutableClock(start)
        val cache = DartEarningsResultCache(Duration.ofHours(24), 2, clock)
        val value = DartEarningsQueryResult(
            EarningsQueryStatus.OK,
            null,
            EarningsInterpretation(EarningsInterpretationStatus.SKIPPED, null),
        )
        val a = key.copy(bsnsYear = 2021)
        val b = key.copy(bsnsYear = 2022)
        val c = key.copy(bsnsYear = 2023)

        cache.put(a, value)
        cache.put(b, value)
        assertThat(cache.get(a)).isNotNull() // a를 최근 사용으로 만든다
        cache.put(c, value)

        assertThat(cache.get(b)).isNull()
        assertThat(cache.get(a)).isNotNull()
        assertThat(cache.get(c)).isNotNull()
    }

    @Test
    fun `동시 요청도 분당 한도를 넘지 않는다`() {
        val clock = MutableClock(start)
        val limiter = DartEarningsRateLimiter(perMinute = 5, perDay = 30, clock = clock)
        val pool = Executors.newFixedThreadPool(20)
        val ready = CountDownLatch(1)
        try {
            val futures = (1..20).map {
                pool.submit<Long?> {
                    ready.await()
                    limiter.tryAcquire("user-a")
                }
            }
            ready.countDown()
            val allowed = futures.count { it.get(10, TimeUnit.SECONDS) == null }
            assertThat(allowed).isEqualTo(5)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `같은 키가 진행 중이면 두 번째 요청은 DART를 다시 부르지 않는다`() {
        val inner = CountingDartGateway(DartEarningsFixtures.okReplies())
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val blocking = FirstCallBlockingGateway(inner, entered, release)
        val clock = MutableClock(start)
        val service = DartEarningsQueryService(
            DartEarningsFixtures.tool(blocking),
            true,
            DeterministicEarningsInterpretationAdapter(),
        )
        val shared = DartEarningsQueryGuard(
            service = service,
            dataSourceConfigured = true,
            cache = DartEarningsResultCache(Duration.ofHours(24), 500, clock),
            limiter = DartEarningsRateLimiter(5, 30, clock),
        )

        val pool = Executors.newFixedThreadPool(2)
        try {
            val leader = pool.submit<DartEarningsQueryResult> { query(shared, user = "user-a") }
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue()
            val follower = pool.submit<DartEarningsQueryResult> { query(shared, user = "user-b") }
            Thread.sleep(200) // 두 번째 요청이 진행 중인 호출에 합류할 시간을 준다
            release.countDown()

            assertThat(leader.get(10, TimeUnit.SECONDS).status).isEqualTo(EarningsQueryStatus.OK)
            assertThat(follower.get(10, TimeUnit.SECONDS).status).isEqualTo(EarningsQueryStatus.OK)
            assertThat(inner.calls).isEqualTo(3)
        } finally {
            pool.shutdownNow()
        }
    }
}
