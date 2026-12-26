plugins {
	kotlin("jvm") version "2.3.21"
	kotlin("plugin.spring") version "2.3.21"
	id("org.springframework.boot") version "4.1.0"
	id("io.spring.dependency-management") version "1.1.7"
	kotlin("plugin.jpa") version "2.3.21"
}

group = "labs.ranikun"
version = "0.0.1-SNAPSHOT"
description = "Finance Harness backend service"

java {
	toolchain {
		languageVersion = JavaLanguageVersion.of(21)
	}
}

repositories {
	mavenCentral()
}

dependencies {
	implementation("org.springframework.boot:spring-boot-starter-actuator")
	implementation("io.micrometer:micrometer-registry-prometheus")
	implementation("org.springframework.boot:spring-boot-starter-data-jpa")
	implementation("org.springframework.boot:spring-boot-starter-flyway")
	implementation("org.springframework.boot:spring-boot-starter-validation")
	implementation("org.springframework.boot:spring-boot-starter-webmvc")
	implementation("com.fasterxml.uuid:java-uuid-generator:5.2.0")
	// DynamoDB 멱등성 어댑터(finance.journal.idempotency.store=dynamodb 일 때만 사용). identity·platform-services와 같은 BOM 2.60.3.
	implementation(platform("software.amazon.awssdk:bom:2.60.3"))
	implementation("software.amazon.awssdk:dynamodb")
	implementation("org.flywaydb:flyway-database-postgresql")
	implementation("org.jetbrains.kotlin:kotlin-reflect")
	implementation("tools.jackson.module:jackson-module-kotlin")
	runtimeOnly("org.postgresql:postgresql")
	testImplementation("org.springframework.boot:spring-boot-starter-actuator-test")
	testImplementation("org.springframework.boot:spring-boot-starter-data-jpa-test")
	testImplementation("org.springframework.boot:spring-boot-starter-flyway-test")
	testImplementation("org.springframework.boot:spring-boot-starter-webmvc-test")
	testImplementation("org.springframework.boot:spring-boot-testcontainers")
	testImplementation("org.jetbrains.kotlin:kotlin-test-junit5")
	testImplementation("org.testcontainers:testcontainers-junit-jupiter")
	testImplementation("org.testcontainers:testcontainers-postgresql")
	testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

kotlin {
	compilerOptions {
		freeCompilerArgs.addAll("-Xjsr305=strict", "-Xannotation-default-target=param-property")
	}
}

allOpen {
	annotation("jakarta.persistence.Entity")
	annotation("jakarta.persistence.MappedSuperclass")
	annotation("jakarta.persistence.Embeddable")
}

tasks.withType<Test> {
	useJUnitPlatform()
}

// ---------------------------------------------------------------------------------------------
// AWS Lambda 실행 산출물 (RPL-637). main, bootJar, Docker 이미지의 의존성에는 들어가지 않는다.
// Lambda 전용 라이브러리는 lambda* 구성에만 둔다. 구조는 platform-services platform-core/app 과 같다.
// Handler: labs.ranikun.finance.lambda.StreamLambdaHandler::handleRequest
// ---------------------------------------------------------------------------------------------
val lambda: SourceSet by sourceSets.creating {
	compileClasspath += sourceSets.main.get().output
	runtimeClasspath += sourceSets.main.get().output
}

val lambdaImplementation: Configuration by configurations.getting {
	extendsFrom(configurations.implementation.get())
}
val lambdaRuntimeOnly: Configuration by configurations.getting {
	extendsFrom(configurations.runtimeOnly.get())
}

dependencies {
	// springboot4 container 3.0.6 는 Spring Boot 4.0.x 로 빌드됐고 이 저장소는 4.1.0 을 쓴다. 기동 시험(lambdaTest)으로 확인한다.
	lambdaImplementation("com.amazonaws.serverless:aws-serverless-java-container-springboot4:3.0.6")
	lambdaImplementation("com.amazonaws:aws-lambda-java-core:1.4.1")
	// RPL-637: Lambda 시작 시 비밀값을 Secrets Manager에서 읽는다. main·bootJar·Docker 이미지에는 들어가지 않는다.
	lambdaImplementation(platform("software.amazon.awssdk:bom:2.60.3"))
	lambdaImplementation("software.amazon.awssdk:secretsmanager")
	lambdaImplementation("software.amazon.awssdk:ssm")
}

val lambdaTest: SourceSet by sourceSets.creating {
	compileClasspath += sourceSets.main.get().output + lambda.output
	runtimeClasspath += sourceSets.main.get().output + lambda.output
}

val lambdaTestImplementation: Configuration by configurations.getting {
	extendsFrom(configurations.testImplementation.get(), lambdaImplementation)
}
val lambdaTestRuntimeOnly: Configuration by configurations.getting {
	extendsFrom(configurations.testRuntimeOnly.get(), lambdaRuntimeOnly)
}

val lambdaTestTask by tasks.registering(Test::class) {
	group = "verification"
	description = "Lambda 핸들러를 API Gateway 프록시 이벤트로 직접 호출하는 시험 (Testcontainers PostgreSQL 필요)."
	testClassesDirs = lambdaTest.output.classesDirs
	classpath = lambdaTest.runtimeClasspath
	useJUnitPlatform()
}
// check 에만 연결한다. 배포 워크플로(dev-release.yml)의 test 작업은 바꾸지 않는다. PR CI 에서 명시 실행한다.
tasks.named("check") { dependsOn(lambdaTestTask) }

val lambdaZip by tasks.registering(Zip::class) {
	group = "build"
	description = "AWS Lambda 배포 zip (java21). 클래스는 zip 루트, 의존성 jar 는 lib/ 아래."
	archiveBaseName.set("finance-harness-be-lambda")
	// lambda 출력이 먼저 와야 한다. META-INF/spring.factories 는 lambda 쪽 파일이 main 쪽을 포함해 대신 들어간다(EXCLUDE: 중복은 먼저 온 것만 남긴다).
	duplicatesStrategy = DuplicatesStrategy.EXCLUDE
	from(lambda.output)
	from(sourceSets.main.get().output)
	// RDS CA 번들은 Lambda zip 루트의 rds-ca.pem 으로만 넣는다(프로세서가 /var/task/rds-ca.pem 을 고정 경로로 쓴다). bootJar·Docker 이미지에는 넣지 않는다.
	from("docker/rds-ap-northeast-2-bundle.pem") { rename { "rds-ca.pem" } }
	into("lib") {
		from(configurations.named("lambdaRuntimeClasspath"))
	}
}
