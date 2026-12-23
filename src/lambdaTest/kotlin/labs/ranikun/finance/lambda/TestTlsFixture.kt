package labs.ranikun.finance.lambda

import java.nio.file.Files
import java.nio.file.Path

/**
 * 시험 전용 TLS 자료(RPL-637). 실행할 때마다 임시 폴더에 CA와 서버 인증서를 만든다.
 * 개인키와 인증서는 저장소에 두지 않는다. 필요한 도구는 openssl이다(CI 실행기에 있다).
 * SAN은 localhost와 127.0.0.1이다. [wrongCaFile]은 서버 인증서와 다른 CA로, 검증 실패 시험에 쓴다.
 */
class TestTlsFixture private constructor(dir: Path) {
    val serverCert: Path = dir.resolve("server.crt")
    val serverKey: Path = dir.resolve("server.key")
    val caFile: Path = dir.resolve("ca.crt")
    val wrongCaFile: Path = dir.resolve("wrong-ca.crt")

    companion object {
        fun create(): TestTlsFixture {
            val dir = Files.createTempDirectory("finance-lambda-tls-")
            dir.toFile().deleteOnExit()
            val fixture = TestTlsFixture(dir)
            val ext = dir.resolve("ext.cnf")
            Files.writeString(
                ext,
                "subjectAltName=DNS:localhost,IP:127.0.0.1\nbasicConstraints=CA:FALSE\n" +
                    "keyUsage=digitalSignature,keyEncipherment\nextendedKeyUsage=serverAuth\n",
            )
            run(dir, "openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "2",
                "-keyout", dir.resolve("ca.key").toString(), "-out", fixture.caFile.toString(),
                "-subj", "/CN=finance-lambda-test-ca")
            run(dir, "openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "2",
                "-keyout", dir.resolve("wrong.key").toString(), "-out", fixture.wrongCaFile.toString(),
                "-subj", "/CN=finance-lambda-wrong-ca")
            run(dir, "openssl", "req", "-newkey", "rsa:2048", "-nodes",
                "-keyout", fixture.serverKey.toString(), "-out", dir.resolve("server.csr").toString(),
                "-subj", "/CN=localhost")
            run(dir, "openssl", "x509", "-req", "-in", dir.resolve("server.csr").toString(),
                "-CA", fixture.caFile.toString(), "-CAkey", dir.resolve("ca.key").toString(),
                "-CAcreateserial", "-days", "2", "-extfile", ext.toString(), "-out", fixture.serverCert.toString())
            return fixture
        }

        private fun run(dir: Path, vararg command: String) {
            val process = ProcessBuilder(*command).directory(dir.toFile()).redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start()
            check(process.waitFor() == 0) { "openssl step failed: ${command.getOrNull(1)}" }
        }
    }
}
