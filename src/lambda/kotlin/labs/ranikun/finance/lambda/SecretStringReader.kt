package labs.ranikun.finance.lambda

import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

/** 비밀 문자열을 읽는 좁은 경계. 시험에서는 가짜 구현을 넣는다(RPL-637). */
fun interface SecretStringReader {
    /** 비밀의 문자열 값을 돌려준다. 값이 없으면 null. 실패하면 예외를 던진다. */
    fun read(secretArn: String, region: String): String?
}

/**
 * Secrets Manager 구현. 자격 증명은 Lambda 실행 역할의 기본 체인을 쓴다.
 * 제한 시간은 짧게 두고(전체 5초, 시도당 2초), 재시도는 SDK 표준 범위를 따른다.
 */
class AwsSecretStringReader : SecretStringReader {

    private val clients = ConcurrentHashMap<String, SecretsManagerClient>()

    override fun read(secretArn: String, region: String): String? {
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
        return client.getSecretValue { it.secretId(secretArn) }.secretString()
    }
}
