package labs.ranikun.finance.lambda

import software.amazon.awssdk.awscore.AwsRequestOverrideConfiguration
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient
import software.amazon.awssdk.services.ssm.SsmClient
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
 * SSM 파라미터 한 개의 응답. [arn]은 응답이 돌려준 파라미터 ARN이다(없을 수 있다).
 * 값과 ARN은 로그·오류 문구에 나가지 않도록 toString에서 가린다(RPL-636).
 */
data class SsmParameterValue(val arn: String?, val type: String?, val value: String?) {
    override fun toString(): String = "SsmParameterValue(type=$type, hasArn=${arn != null}, value=<redacted>)"
}

/** GetParameters 한 번의 응답: ARN으로 찾은 파라미터와 InvalidParameters 목록. */
data class SsmBatchResult(val parameters: Map<String, SsmParameterValue>, val invalid: Set<String>) {
    override fun toString(): String = "SsmBatchResult(found=${parameters.size}, invalid=${invalid.size})"
}

/** SSM Parameter Store 경계. 요청 항목은 파라미터 ARN이고, 호출자가 10개 이하로 나눠 넘긴다(RPL-636). */
fun interface SecureParameterReader {
    /** ARN들을 WithDecryption으로 한 번에 읽는다. 결과 맵의 키는 응답의 파라미터 ARN이다. [timeout]은 이 호출의 남은 시간이다. */
    fun read(arns: List<String>, region: String, timeout: Duration): SsmBatchResult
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

/**
 * SSM Parameter Store 구현(GetParameters, WithDecryption=true). 엔드포인트는 고정하지 않는다.
 * IPv6·듀얼스택은 SDK 표준 설정(AWS_USE_DUALSTACK_ENDPOINT 등)을 따른다.
 */
class AwsSecureParameterReader(
    /** 리전별 클라이언트를 만드는 지점. 운영은 기본값을 쓰고, 시험만 가짜 클라이언트를 넣는다. */
    private val clientFactory: (String) -> SsmClient = ::buildSsmClient,
) : SecureParameterReader {

    private val clients = ConcurrentHashMap<String, SsmClient>()

    override fun read(arns: List<String>, region: String, timeout: Duration): SsmBatchResult {
        val client = clients.computeIfAbsent(region) { regionName -> clientFactory(regionName) }
        val attempt = if (timeout < ATTEMPT_LIMIT) timeout else ATTEMPT_LIMIT
        val response = client.getParameters { request ->
            request.names(arns)
                .withDecryption(true)
                .overrideConfiguration(
                    AwsRequestOverrideConfiguration.builder()
                        .apiCallTimeout(timeout)
                        .apiCallAttemptTimeout(attempt)
                        .build(),
                )
        }
        // 응답 ARN으로 키를 잡는다. 요청 순서나 이름에 기대지 않으므로 다른 계정의 값이 섞이지 않는다.
        return SsmBatchResult(
            parameters = response.parameters()
                .filter { it.arn() != null }
                .associate { p -> p.arn() to SsmParameterValue(p.arn(), p.typeAsString(), p.value()) },
            invalid = response.invalidParameters().toSet(),
        )
    }

    private companion object {
        val ATTEMPT_LIMIT: Duration = Duration.ofSeconds(2)
    }
}

/** 운영 SSM 클라이언트. 호출 제한 5초, 시도 제한 2초(읽기 호출마다 남은 시간으로 다시 좁힌다). */
private fun buildSsmClient(regionName: String): SsmClient =
    SsmClient.builder()
        .region(Region.of(regionName))
        .overrideConfiguration(
            ClientOverrideConfiguration.builder()
                .apiCallTimeout(Duration.ofSeconds(5))
                .apiCallAttemptTimeout(Duration.ofSeconds(2))
                .build(),
        )
        .build()
