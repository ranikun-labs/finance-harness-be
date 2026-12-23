package labs.ranikun.finance.lambda

import software.amazon.awssdk.awscore.AwsRequestOverrideConfiguration
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

/** 비밀 문자열을 읽는 좁은 경계. 시험에서는 가짜 구현을 넣는다(RPL-637). */
fun interface SecretStringReader {
    /**
     * 비밀의 문자열 값을 돌려준다. 값이 없으면 null. 실패하면 예외를 던진다.
     * [timeout]은 이 한 번의 호출에 허용된 남은 시간이다. 호출자가 전체 예산에서 나눠 준다.
     */
    fun read(secretArn: String, region: String, timeout: Duration): String?
}

/**
 * Secrets Manager 구현. 자격 증명은 Lambda 실행 역할의 기본 체인을 쓴다.
 * 호출마다 전달받은 남은 시간을 요청 제한 시간으로 쓴다. 시도 제한은 2초를 넘지 않는다.
 * 클라이언트 전체 제한(5초)은 호출 경계가 빠졌을 때를 대비한 상한이다.
 */
class AwsSecretStringReader : SecretStringReader {

    private val clients = ConcurrentHashMap<String, SecretsManagerClient>()

    override fun read(secretArn: String, region: String, timeout: Duration): String? {
        val client = clients.computeIfAbsent(region) { regionName ->
            SecretsManagerClient.builder()
                .region(Region.of(regionName))
                .overrideConfiguration(
                    ClientOverrideConfiguration.builder()
                        .apiCallTimeout(Duration.ofSeconds(5))
                        .apiCallAttemptTimeout(Duration.ofSeconds(2))
                        .build(),
                )
                .build()
        }
        val attempt = if (timeout < ATTEMPT_LIMIT) timeout else ATTEMPT_LIMIT
        return client.getSecretValue { request ->
            request.secretId(secretArn)
                .overrideConfiguration(
                    AwsRequestOverrideConfiguration.builder()
                        .apiCallTimeout(timeout)
                        .apiCallAttemptTimeout(attempt)
                        .build(),
                )
        }.secretString()
    }

    private companion object {
        val ATTEMPT_LIMIT: Duration = Duration.ofSeconds(2)
    }
}
