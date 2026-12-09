# === Build stage ===
# digest pin: 이미지 변경 시 docker manifest inspect로 AMD64 digest 재조회 필요
FROM eclipse-temurin:21-jdk-alpine@sha256:c07bb82e004a166b5d3d63b84ad70e2e822f228505e2e0c0b8dfdc2890d22f13 AS build
WORKDIR /notifier

# 릴리스 태그 버전 주입 (docker.yml build-args) — 기본값은 로컬 빌드용
ARG VERSION=0.0.0

# Gradle wrapper + 빌드 설정 (의존성 레이어 캐시용 — src 변경 시 재다운로드 방지)
COPY gradlew settings.gradle.kts build.gradle.kts gradle.properties ./
COPY gradle/ gradle/
RUN ./gradlew dependencies --no-daemon

# 소스 복사 및 빌드
# -x check: 정적 분석(spotbugs, pmd, spotless)과 테스트는 CI(release.yml)에서 실행하므로
#           Docker 빌드에서는 JAR 생성만 수행 (config/ 룰 파일은 check 태스크에서만 참조되어 불필요)
COPY src/ src/
RUN ./gradlew build -x check --no-daemon -Pversion=${VERSION}

# === Runtime stage ===
# digest pin: 이미지 변경 시 docker manifest inspect로 AMD64 digest 재조회 필요
FROM eclipse-temurin:21-jre-alpine@sha256:5d7689f47d670aca766b9503a70bccc2d73b4eb9221ae8f714ae958313c4ce70

# 베이스 이미지(Alpine 3.24) 내장 OS 패키지 CVE 대응 (CVE-2026-93990, 2026-09-30) —
# 위 digest는 재고정해도 CVE 공개일 이전 빌드라 동일하게 취약한 libexpat 2.8.4-r0을 포함한다
# (aaa-collector CVE-2026-14456/76956/76957 대응과 같은 문제 구조). Alpine 3.24 저장소에는
# 수정판(2.8.5-r0)이 이미 배포돼 있으므로, 베이스 이미지 리빌드를 기다리지 않고 해당 패키지만
# 타겟 업그레이드한다 — JDK/JRE 계층의 digest 고정(재현성)은 그대로 유지.
# 추가(CVE-2026-111497, 2026-10-27): brotli-libs 1.2.0-r1(HIGH, 디코더 OOB Write)이 릴리스 Docker Trivy 게이트에서
# 걸렸다. 위와 같은 digest(b48e02e0)에서 apk policy로 확인한 결과 Alpine 3.24 main에 수정판 1.2.1-r0이 배포돼 있다.
# 재점검(2026-12-03): digest 5d7689f4의 내장 openssl 3.5.9-r1, busybox 1.37.0-r31이 CVE-2026-107494,
# CVE-2026-124709, CVE-2026-140044(HIGH)에 해당한다. 우회 줄을 유지한다.
# busybox 계열은 openssl만 올려서는 따라 올라가지 않아 직접 지정한다(수정판 1.37.0-r32).
# 추가(CVE-2026-119373/119374/119379, 2026-12-09): sqlite-libs 3.53.4-r0(HIGH, gpg 의존)이 주간 CVE 스캔에서
# 걸렸다. 최신 21-jre-alpine digest도 3.53.4-r0을 담고 있고, Alpine 3.24 저장소에는 수정판 3.54.1-r0이 배포돼 있다.
# 만료 게이트: AlpineOsPackageOverrideExpiryTest(src/test/.../arch/)가 패키지별 기한(각 14일)이 지나면
# ./gradlew test를 실패시킨다 — 기한이 된 패키지만 베이스 이미지가 흡수했는지 확인해, 흡수했다면 이 RUN 줄의
# 해당 패키지와 테스트의 해당 상수·메서드를 함께 삭제하고 아니면 기한을 14일 뒤로 갱신한다.
RUN apk upgrade --no-cache openssl libcrypto3 libssl3 libexpat brotli-libs busybox busybox-binsh ssl_client sqlite-libs

# 비루트 유저 생성 + 로그/힙덤프 디렉토리 준비 (read_only 컨테이너에서 notifier 유저 쓰기 권한 보장)
# UID/GID 1006 — collector(1004)·analyzer(1005)와 비충돌 (REQ-NOTIFIER-FOUNDATION-020, 2026-07-05 확정)
RUN addgroup -S -g 1006 notifier && adduser -S -u 1006 notifier -G notifier \
    && mkdir -p /var/log/aaa-notifier/dump && chown -R notifier:notifier /var/log/aaa-notifier

# 애플리케이션 JAR 복사
WORKDIR /notifier
COPY --chown=notifier:notifier --from=build /notifier/build/libs/aaa-notifier.jar aaa-notifier.jar

USER notifier
EXPOSE 8080

# 헬스체크: Spring Actuator /actuator/health/liveness (Alpine BusyBox wget 사용)
# liveness는 JVM/프로세스 생존만 반영(외부 의존성 미포함) — Redis 일시 장애로 aggregate health가 DOWN이 되어도
# Docker HEALTHCHECK/CD --wait가 정상 배포를 오탐 롤백하지 않도록 분리한다.
HEALTHCHECK --interval=30s --timeout=10s --start-period=60s --retries=3 \
  CMD wget -qO- http://localhost:8080/actuator/health/liveness || exit 1

# JVM 옵션: TECHSPEC 10.3절 기준 (컨테이너 limit 600MB에 맞춘 힙/메타스페이스/다이렉트 상한)
# collector의 AIA chasing 2프로퍼티는 미이식 — koreaexim TLS 전용이며, 텔레그램은 유효 인증서 체인이라 불필요.
ENTRYPOINT ["java", \
  "-Xms64m", "-Xmx192m", \
  "-XX:MaxMetaspaceSize=128m", "-XX:MaxDirectMemorySize=64m", \
  "-XX:+ExitOnOutOfMemoryError", \
  "-XX:+HeapDumpOnOutOfMemoryError", \
  "-XX:HeapDumpPath=/var/log/aaa-notifier/dump/", \
  "-XX:ErrorFile=/var/log/aaa-notifier/dump/hs_err_pid%p.log", \
  "-Duser.timezone=Asia/Seoul", \
  "-jar", "aaa-notifier.jar"]
