package com.aaa.notifier.filter;

import static org.assertj.core.api.Assertions.assertThat;

import com.aaa.notifier.stream.Market;
import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * 장전 적재 통합 테스트 (REQ-001/003, AC-1 ③, AC-2) — 실 MySQL + 실 Redis.
 *
 * <p>SQL 3종이 운영 스키마 형태의 테이블에서 실제로 동작하는지(행 매퍼·IN 서브쿼리·날짜 경계)와, 유효 등급 초기화가 Redis에 실제로 반영·승계되는지를 확인한다.
 * 쿼리 횟수 단언(AC-1 ①)은 {@link ReferenceDataLoaderTest}가 맡는다.
 */
@SpringBootTest(properties = "notifier.filter.enabled=true")
@ActiveProfiles("test")
@Testcontainers
@Tag("integration")
@Import(FixedClockConfiguration.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@DisplayName("장전 적재 통합 테스트 (실 MySQL + Redis)")
class FilterReferenceIntegrationTest {

    @Container
    @ServiceConnection
    @SuppressWarnings("resource")
    private static final MySQLContainer<?> MYSQL =
            new MySQLContainer<>("mysql:8.4").withInitScript("filter/schema.sql");

    @Container
    @ServiceConnection
    @SuppressWarnings("resource")
    private static final GenericContainer<?> REDIS =
            new GenericContainer<>("redis:8-alpine").withExposedPorts(6379);

    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private StringRedisTemplate redisTemplate;
    @Autowired private ReferenceDataRefresher refresher;
    @Autowired private ReferenceDataHolder holder;

    private long stockId;

    @BeforeEach
    void setUp() {
        FilterDbFixtures.truncate(jdbcTemplate);
        redisTemplate.delete(FilterKeys.grade("005930", "D20"));
        stockId = FilterDbFixtures.insertStock(jdbcTemplate, "005930", "KOSPI");
        jdbcTemplate.update("UPDATE stocks SET name_ko = ? WHERE id = ?", "삼성전자", stockId);
        FilterDbFixtures.insertFlatOhlcv(jdbcTemplate, stockId, 25, "30000", "100", 1_000_000L);
        FilterDbFixtures.insertBands(
                jdbcTemplate,
                stockId,
                "D20",
                "PROMOTE",
                List.of(
                        new String[] {"21000", "30490", "BUY"},
                        new String[] {"30500", "39000", "STRONG_BUY"}));
        FilterDbFixtures.insertBands(
                jdbcTemplate,
                stockId,
                "D20",
                "DEMOTE",
                List.of(
                        new String[] {"21000", "29790", "BUY"},
                        new String[] {"29800", "39000", "STRONG_BUY"}));
    }

    @Test
    @DisplayName(
            "SPEC-SIGNAL-PRICECURVE-001 AC-006 — 장전 cron 1회로 signal_price_curves가 1회 SELECT·조립된다")
    void domesticPreOpen_loadsPriceCurve() {
        // Arrange
        FilterDbFixtures.insertCurve(
                jdbcTemplate,
                stockId,
                "D20",
                "30000",
                "[{\"price\":29000,\"score\":0.02},"
                        + "{\"price\":30000,\"score\":0.04},"
                        + "{\"price\":31000,\"score\":0.01}]");

        // Act
        refresher.onDomesticPreOpen();

        // Assert
        StockReference reference = holder.current().find(Market.DOMESTIC, "005930").orElseThrow();
        assertThat(reference.priceCurves()).containsOnlyKeys("D20");
        assertThat(reference.priceCurves().get("D20").scoreAt(new BigDecimal("30000")))
                .isEqualByComparingTo("0.04");
    }

    @Test
    @DisplayName("AC-1 — 장전 cron 1회로 참조 데이터·밴드가 프로세스 메모리에 적재된다")
    void domesticPreOpen_loadsReferenceIntoMemory() {
        // Act
        refresher.onDomesticPreOpen();

        // Assert
        StockReference reference = holder.current().find(Market.DOMESTIC, "005930").orElseThrow();
        assertThat(reference.stockId()).isEqualTo(stockId);
        assertThat(reference.prevClose()).isEqualByComparingTo("30000");
        assertThat(reference.averageVolume()).isEqualByComparingTo("1000000");
        assertThat(reference.atr()).isEqualByComparingTo("200");
        assertThat(reference.bands()).containsOnlyKeys("D20");
    }

    @Test
    @DisplayName("알림 본문 표기용 종목명(stocks.name_ko)이 참조 데이터와 함께 적재된다")
    void domesticPreOpen_loadsStockName() {
        // Act
        refresher.onDomesticPreOpen();

        // Assert
        assertThat(holder.current().find(Market.DOMESTIC, "005930").orElseThrow().name())
                .isEqualTo("삼성전자");
    }

    @Test
    @DisplayName("AC-1 ③ — 미존재 유효 등급이 전일 종가 DEMOTE 파티션 등급으로 초기화된다")
    void domesticPreOpen_initializesMissingGradeFromDemote() {
        // Act
        refresher.onDomesticPreOpen();

        // Assert — 전일 종가 30,000: PROMOTE=BUY, DEMOTE=STRONG_BUY → DEMOTE 기준
        assertThat(redisTemplate.opsForValue().get(FilterKeys.grade("005930", "D20")))
                .isEqualTo("STRONG_BUY");
        assertThat(redisTemplate.getExpire(FilterKeys.grade("005930", "D20")))
                .as("장 마감(15:30)까지 TTL — 10:00 기준 5.5시간")
                .isBetween(19_000L, 19_800L);
    }

    @Test
    @DisplayName("AC-2 — 장중 재시작 시 기존 유효 등급을 덮어쓰지 않고 승계한다")
    void restart_inheritsExistingGrade() {
        // Arrange
        redisTemplate.opsForValue().set(FilterKeys.grade("005930", "D20"), "HOLD");

        // Act
        refresher.onApplicationReady();

        // Assert
        assertThat(redisTemplate.opsForValue().get(FilterKeys.grade("005930", "D20")))
                .isEqualTo("HOLD");
        assertThat(holder.current().find(Market.DOMESTIC, "005930")).isPresent();
    }

    @Test
    @DisplayName(
            "SPEC-COLLECTOR-AFTERMKT-002 AC-AM2-014 — 국내 장전 cron 적재는 기존 유효 등급을 새 스냅샷 등급으로 덮어쓰고 장 마감 TTL을 건다")
    void domesticPreOpen_overwritesExistingGrade() {
        // Arrange — 묵은 기준으로 세운 등급(만료 없음)
        redisTemplate.opsForValue().set(FilterKeys.grade("005930", "D20"), "HOLD");

        // Act
        refresher.onDomesticPreOpen();

        // Assert — 전일 종가 30,000의 DEMOTE 등급
        assertThat(redisTemplate.opsForValue().get(FilterKeys.grade("005930", "D20")))
                .isEqualTo("STRONG_BUY");
        assertThat(redisTemplate.getExpire(FilterKeys.grade("005930", "D20")))
                .as("장 마감(15:30)까지 TTL — 10:00 기준 5.5시간")
                .isBetween(19_000L, 19_800L);
    }
}
