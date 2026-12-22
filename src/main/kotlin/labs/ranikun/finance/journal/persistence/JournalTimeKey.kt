package labs.ranikun.finance.journal.persistence

import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.Locale

/**
 * DynamoDB에 저장하는 시각의 고정폭 숫자 표현. 문자열 순서가 시간 순서와 같다.
 *
 * 형식: 14자리 (epoch 초 + [SECOND_OFFSET]) + 6자리 마이크로초. 음수 연도와 10000년 이후도 같은 폭으로 정렬된다.
 * 연도 문자열(`uuuu`)은 음수와 5자리 연도에서 정렬이 깨지므로 쓰지 않는다.
 * PostgreSQL timestamptz/timestamp가 저장하는 범위(기원전 4713년~서기 294276년)를 모두 담는다.
 * 저장된 데이터가 없는 단계에서만 형식을 바꿀 수 있다.
 */
internal object JournalTimeKey {

    /**
     * epoch 초에 더해 음수를 없앤다. PostgreSQL 범위 최솟값(기원전 4713년, 약 -2.1e11초)과 최댓값(서기 294276년, 약 9.3e12초)을
     * 모두 담는다. 저장 가능한 epoch 초 범위는 [-1e13, 9e13)이다.
     */
    private const val SECOND_OFFSET = 10_000_000_000_000L

    fun ofInstant(instant: Instant): String = encode(instant.epochSecond, instant.nano / 1_000)

    fun ofLocal(local: LocalDateTime): String = encode(local.toEpochSecond(ZoneOffset.UTC), local.nano / 1_000)

    fun instant(key: String): Instant {
        val (seconds, micros) = decode(key)
        return Instant.ofEpochSecond(seconds, micros * 1_000)
    }

    fun local(key: String): LocalDateTime {
        val (seconds, micros) = decode(key)
        return LocalDateTime.ofEpochSecond(seconds, (micros * 1_000).toInt(), ZoneOffset.UTC)
    }

    private fun encode(epochSecond: Long, micros: Int): String {
        val shifted = epochSecond + SECOND_OFFSET
        require(shifted in 0 until 100_000_000_000_000L) { "Journal time is outside the storable range." }
        // Locale.ROOT: 기본 Locale이 아라비아 숫자 체계(ar-EG 등)면 %d가 비ASCII 숫자를 찍어 정렬 키가 깨진다.
        return String.format(Locale.ROOT, "%014d%06d", shifted, micros)
    }

    private fun decode(key: String): Pair<Long, Long> {
        require(key.length == 20) { "Malformed journal time key." }
        return Pair(key.substring(0, 14).toLong() - SECOND_OFFSET, key.substring(14).toLong())
    }
}
