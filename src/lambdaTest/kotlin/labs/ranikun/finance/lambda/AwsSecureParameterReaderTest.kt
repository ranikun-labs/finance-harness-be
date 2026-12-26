package labs.ranikun.finance.lambda

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import software.amazon.awssdk.services.ssm.SsmClient
import software.amazon.awssdk.services.ssm.model.GetParametersRequest
import software.amazon.awssdk.services.ssm.model.GetParametersResponse
import software.amazon.awssdk.services.ssm.model.Parameter
import software.amazon.awssdk.services.ssm.model.ParameterType
import java.time.Duration

/**
 * SSM 읽기 어댑터 시험(RPL-636). 가짜 SsmClient로 요청(WithDecryption=true, 이름 목록)과 응답 변환(ARN 대응, 무효 목록)을 본다.
 * AWS 호출은 하지 않는다.
 */
class AwsSecureParameterReaderTest {

    private val arnA = "arn:aws:ssm:ap-northeast-2:123456789012:parameter/ranikun/dev/svc/a"
    private val arnB = "arn:aws:ssm:ap-northeast-2:123456789012:parameter/ranikun/dev/svc/b"
    private val arnBad = "arn:aws:ssm:ap-northeast-2:123456789012:parameter/ranikun/dev/svc/bad"
    private val valueA = "fixture-value-a-0123456789abcdefgh"

    @Test
    fun requestsDecryptionAndMapsTheResponseByParameterArn() {
        val fake = FakeSsmClient(
            GetParametersResponse.builder()
                .parameters(
                    Parameter.builder().arn(arnA).name("a").type(ParameterType.SECURE_STRING).value(valueA).build(),
                )
                .invalidParameters(arnBad)
                .build(),
        )
        val reader = AwsSecureParameterReader(clientFactory = { fake })

        val result = reader.read(listOf(arnA, arnBad), "ap-northeast-2", Duration.ofSeconds(2))

        val request = fake.requests.single()
        assertThat(request.withDecryption()).isTrue()
        assertThat(request.names()).containsExactly(arnA, arnBad)
        assertThat(result.parameters.keys).containsExactly(arnA)
        assertThat(result.parameters.getValue(arnA).value).isEqualTo(valueA)
        assertThat(result.parameters.getValue(arnA).type).isEqualTo("SecureString")
        assertThat(result.invalid).containsExactly(arnBad)
        assertThat(result.toString()).doesNotContain(valueA)
    }

    @Test
    fun responseParameterWithAnotherArnIsNotMappedToTheRequestedOne() {
        val fake = FakeSsmClient(
            GetParametersResponse.builder()
                .parameters(Parameter.builder().arn(arnB).name("b").type(ParameterType.SECURE_STRING).value(valueA).build())
                .build(),
        )
        val result = AwsSecureParameterReader(clientFactory = { fake }).read(listOf(arnA), "ap-northeast-2", Duration.ofSeconds(2))
        assertThat(result.parameters.keys).containsExactly(arnB)
    }

    /** 가짜 SSM 클라이언트. GetParameters 한 가지만 구현하고 요청을 기록한다. */
    private class FakeSsmClient(private val response: GetParametersResponse) : SsmClient {
        val requests = mutableListOf<GetParametersRequest>()

        override fun getParameters(request: GetParametersRequest): GetParametersResponse {
            requests += request
            return response
        }

        override fun serviceName(): String = "ssm"

        override fun close() {}
    }
}
