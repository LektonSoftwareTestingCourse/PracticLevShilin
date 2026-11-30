package com.processing.authorization.repositories;

import com.processing.authorization.entities.LimitUsage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;

@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Testcontainers
class LimitUsageRepositoryIT {

    private static final LocalDate USAGE_DATE = LocalDate.of(2026, 1, 15);
    private static final BigDecimal DAILY_LIMIT = new BigDecimal("1000.00");
    private static final BigDecimal MONTHLY_LIMIT = new BigDecimal("2000.00");

    @Container
    @ServiceConnection
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @Autowired
    private LimitUsageRepository repository;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private TransactionTemplate transactions;

    private String pan;

    @BeforeEach
    void clearLimitUsage() {
        transactions.executeWithoutResult(status ->
                jdbc.execute("TRUNCATE TABLE limit_usage RESTART IDENTITY CASCADE"));
        pan = String.format(Locale.ROOT, "400000%010d", ThreadLocalRandom.current().nextLong(10_000_000_000L));
    }

    @Test
    void insertsFirstUsage() {
        assertThat(upsert("250.25", MONTHLY_LIMIT)).isOne();

        assertUsage("250.25", "250.25");
    }

    @Test
    void updatesTheSameRowUpToAndIncludingDailyLimit() {
        assertThat(upsert("250.25", MONTHLY_LIMIT)).isOne();
        List<LimitUsage> initialRows = transactions.execute(status -> repository.findAll());

        assertThat(upsert("749.75", MONTHLY_LIMIT)).isOne();

        LimitUsage updated = assertUsage("1000.00", "1000.00");
        assertThat(initialRows).singleElement().extracting(LimitUsage::getId).isEqualTo(updated.getId());
    }

    @Test
    void leavesUsageUnchangedWhenDailyLimitWouldBeExceeded() {
        assertThat(upsert("1000.00", MONTHLY_LIMIT)).isOne();

        assertThat(upsert("0.01", MONTHLY_LIMIT)).isZero();

        assertUsage("1000.00", "1000.00");
    }

    @Test
    void leavesUsageUnchangedWhenOnlyMonthlyLimitWouldBeExceeded() {
        BigDecimal monthlyLimit = new BigDecimal("600.00");
        assertThat(upsert("600.00", monthlyLimit)).isOne();

        assertThat(upsert("0.01", monthlyLimit)).isZero();

        assertUsage("600.00", "600.00");
    }

    private int upsert(String amount, BigDecimal monthlyLimit) {
        return transactions.execute(status ->
                repository.upsertLimitUsage(pan, USAGE_DATE, new BigDecimal(amount), DAILY_LIMIT, monthlyLimit));
    }

    private LimitUsage assertUsage(String daily, String monthly) {
        List<LimitUsage> rows = transactions.execute(status -> repository.findAll());
        assertThat(rows).hasSize(1);
        LimitUsage usage = rows.getFirst();
        assertThat(usage.getPan()).isEqualTo(pan);
        assertThat(usage.getUsageDate()).isEqualTo(USAGE_DATE);
        assertThat(usage.getDailyAmount()).isEqualByComparingTo(daily);
        assertThat(usage.getMonthlyAmount()).isEqualByComparingTo(monthly);
        return usage;
    }
}
