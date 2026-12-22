package labs.ranikun.finance.journal.persistence

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.Locale

/**
 * 시각 정렬 키의 왕복, 저장 범위 경계, 범위 밖 거부, 기본 Locale 독립성을 확인한다. Docker 없이 실행된다.
 */
class JournalTimeKeyTests {

    // 저장 가능한 epoch 초 범위는 [-1e13, 9e13)이다. 이 값은 JournalTimeKey.SECOND_OFFSET과 14자리 폭에서 정해진다.
    private val minEpochSecond = -10_000_000_000_000L
    private val maxEpochSecond = 89_999_999_999_999L

    @Test
    fun instantAndLocalRoundTripKeepMicroseconds() {
        val instant = Instant.ofEpochSecond(1_786_512_600L, 123_456_000)
        val local = LocalDateTime.ofInstant(instant, ZoneOffset.UTC)

        assertThat(JournalTimeKey.instant(JournalTimeKey.ofInstant(instant))).isEqualTo(instant)
        assertThat(JournalTimeKey.local(JournalTimeKey.ofLocal(local))).isEqualTo(local)
    }

    @Test
    fun keysAreFixedWidthAndSortInTimeOrderAcrossNegativeAndFutureYears() {
        val times = listOf(
            Instant.ofEpochSecond(-62_167_219_200L),   // 0000-01-01
            Instant.ofEpochSecond(-1L, 999_999_000),
            Instant.ofEpochSecond(0L),
            Instant.ofEpochSecond(253_402_300_799L),   // 9999-12-31
            Instant.ofEpochSecond(253_402_300_800L),   // 10000-01-01
        )

        val keys = times.map { JournalTimeKey.ofInstant(it) }

        assertThat(keys).allSatisfy { assertThat(it).hasSize(20).matches("[0-9]{20}") }
        assertThat(keys).isSorted()
    }

    @Test
    fun storableRangeBoundariesRoundTrip() {
        val min = Instant.ofEpochSecond(minEpochSecond)
        val max = Instant.ofEpochSecond(maxEpochSecond, 999_999_000)

        assertThat(JournalTimeKey.instant(JournalTimeKey.ofInstant(min))).isEqualTo(min)
        assertThat(JournalTimeKey.instant(JournalTimeKey.ofInstant(max))).isEqualTo(max)
        assertThat(JournalTimeKey.ofInstant(min)).isLessThan(JournalTimeKey.ofInstant(max))
    }

    @Test
    fun valuesOutsideStorableRangeAreRejected() {
        assertThatThrownBy { JournalTimeKey.ofInstant(Instant.ofEpochSecond(minEpochSecond - 1)) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { JournalTimeKey.ofInstant(Instant.ofEpochSecond(maxEpochSecond + 1)) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { JournalTimeKey.ofLocal(LocalDateTime.of(-400_000, 1, 1, 0, 0)) }
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun malformedKeyIsRejected() {
        assertThatThrownBy { JournalTimeKey.instant("1234") }
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun keyDigitsAreAsciiEvenWhenDefaultLocaleUsesArabicDigits() {
        val original = Locale.getDefault()
        try {
            // 아라비아 숫자 체계를 명시해 Formatter가 비ASCII 숫자를 찍는 조건을 확실히 만든다.
            Locale.setDefault(Locale.forLanguageTag("ar-EG-u-nu-arab"))
            val instant = Instant.ofEpochSecond(1_786_512_600L, 123_456_000)

            val key = JournalTimeKey.ofInstant(instant)

            assertThat(key).matches("[0-9]{20}")
            assertThat(JournalTimeKey.instant(key)).isEqualTo(instant)
        } finally {
            Locale.setDefault(original)
        }
    }
}
