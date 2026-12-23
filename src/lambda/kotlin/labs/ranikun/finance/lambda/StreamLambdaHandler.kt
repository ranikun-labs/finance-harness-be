package labs.ranikun.finance.lambda

import com.amazonaws.serverless.exceptions.ContainerInitializationException
import com.amazonaws.serverless.proxy.model.AwsProxyRequest
import com.amazonaws.serverless.proxy.model.AwsProxyResponse
import com.amazonaws.serverless.proxy.spring.SpringBootLambdaContainerHandler
import com.amazonaws.services.lambda.runtime.Context
import com.amazonaws.services.lambda.runtime.RequestStreamHandler
import labs.ranikun.finance.FinanceHarnessBeApplication
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.OutputStream

/**
 * AWS Lambda 진입점 (API Gateway REST API 프록시 이벤트, payload 1.0, java21).
 *
 * Handler: `labs.ranikun.finance.lambda.StreamLambdaHandler::handleRequest`
 * `lambda` 프로필은 여기서 고정한다. 앱 포트·관리 포트를 열지 않고 API Gateway 이벤트만 받는다.
 *
 * 신뢰 경계: 인증은 Gateway가 만든 `X-Finance-*` 봉투를 `FinanceTrustedContextFilter`가 검증하는 방식이다.
 * 이 핸들러를 API Gateway 없이 공개 Function URL 등으로 직접 노출하면 호출자가 같은 헤더를 위조할 수 있다.
 * 진입 구성 조건은 docs/lambda-runtime.md 를 따른다.
 *
 * SnapStart 주의: 초기화 시점에 만든 값(비밀값, 난수 시드, 열린 연결)은 복원본끼리 공유된다.
 * 이 핸들러는 초기화 때 `ProtectedValueEnvironmentPostProcessor`가 `APP_PROTECTED_VALUE_REFS`로 읽은 서비스 비밀을 컨텍스트(필터)에 담는다(평문 환경변수 아님).
 * 따라서 SnapStart를 켜기 전에 비밀값 보관 방식을 정해야 한다(docs/lambda-runtime.md 참고). 그 전까지 SnapStart는 끈다.
 */
class StreamLambdaHandler : RequestStreamHandler {

    override fun handleRequest(input: InputStream, output: OutputStream, context: Context) {
        // 라이브러리가 헤더를 합치기 전에 이벤트 원본을 본다(RPL-645). 모호한 신원 봉투는 업무 코드 전에 거절한다.
        val event = input.readAllBytes()
        if (LambdaEnvelopeGuard.isAmbiguous(event)) {
            output.write(LambdaEnvelopeGuard.rejectResponse())
            return
        }
        HANDLER.proxyStream(ByteArrayInputStream(event), output, context)
    }

    companion object {
        const val LAMBDA_PROFILE = "lambda"

        private val HANDLER: SpringBootLambdaContainerHandler<AwsProxyRequest, AwsProxyResponse> = try {
            SpringBootLambdaContainerHandler.getAwsProxyHandler(FinanceHarnessBeApplication::class.java, LAMBDA_PROFILE)
        } catch (e: ContainerInitializationException) {
            // 초기화 단계에서 크게 실패시켜, 절반만 뜬 컨텍스트로 요청을 받지 않게 한다.
            throw IllegalStateException("Could not initialize the Spring context for Lambda", e)
        }
    }
}
