package com.aaa.notifier.arch;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * {@code Dockerfile} 런타임 스테이지의 {@code apk
 * upgrade}(openssl/libcrypto3/libssl3/libexpat/brotli-libs)가 방치되지 않도록 강제하는 만료 게이트.
 *
 * <p>2026-10-27에 brotli-libs(CVE-2026-111497, 수정판 1.2.1-r0)가 같은 줄에 추가됐다. 이 만료 게이트가 함께 관리한다.
 *
 * <p>베이스 이미지({@code eclipse-temurin:21-jre-alpine})는 digest로 고정돼 있어 재현 가능하지만, 그 안에 내장된 Alpine OS
 * 패키지는 이미지가 리빌드되기 전까지 그대로 남는다. Alpine 3.24 저장소에는 수정판(2.8.5-r0)이 이미 배포돼 있으므로, digest 재고정 대신 {@code
 * Dockerfile}에서 해당 패키지만 타겟 업그레이드했다(aaa-collector CVE-2026-14456/76956/76957 대응과 동일한 문제 구조).
 *
 * <p>2026-12-03 재점검에서 베이스 이미지 내장 openssl 3.5.9-r1, busybox 1.37.0-r31이 CVE-2026-107494,
 * CVE-2026-124709, CVE-2026-140044에 해당해 우회를 유지했다. 삭제 전에는 패키지 버전만 보지 말고 우회 줄을 뺀 이미지를 Trivy로 스캔해
 * 확인한다.
 *
 * <p>2026-12-09에 sqlite-libs(CVE-2026-119373/119374/119379, 수정판 3.54.1-r0)가 같은 줄에 추가됐다.
 *
 * <p>현재 삭제 기준: openssl ≥ 3.5.10-r0, busybox ≥ 1.37.0-r32, sqlite-libs ≥ 3.54.1-r0을 포함해 아래 버전 조건을 모두
 * 충족해야 한다.
 *
 * <p><b>만료 시 조치</b>: 베이스 이미지가 리빌드되어 libexpat ≥ 2.8.5-r0, brotli-libs ≥ 1.2.1-r0을 기본 포함하는지 {@code
 * docker pull}+{@code apk info}로 확인한다. 흡수했다면 {@code Dockerfile}의 {@code apk upgrade} 줄과 이 테스트를 함께
 * 삭제한다. 아직 미흡수라면 {@link #REVIEW_BY}를 새 날짜로 갱신한다.
 */
class AlpineOsPackageOverrideExpiryTest {

    private static final LocalDate REVIEW_BY = LocalDate.of(2027, 1, 2);

    @Test
    @DisplayName("Alpine OS 패키지(openssl/libexpat/brotli-libs) 타겟 업그레이드 검토 기한이 지나지 않아야 한다")
    void alpineOsPackageOverrideMustBeReviewedBeforeExpiry() {
        assertThat(LocalDate.now())
                .as(
                        "Dockerfile의 openssl/libexpat/brotli-libs apk upgrade(CVE-2026-93990, 111497, 107494, 124709 대응) "
                                + "검토 기한이 지났다. "
                                + "eclipse-temurin:21-jre-alpine 최신 digest가 이 CVE들을 흡수했는지 확인하고, "
                                + "흡수했다면 Dockerfile의 apk upgrade 줄과 이 테스트를 함께 삭제한다. "
                                + "아직 미흡수이면 REVIEW_BY를 갱신한다.")
                .isBefore(REVIEW_BY);
    }
}
