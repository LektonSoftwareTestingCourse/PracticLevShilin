package com.processing.cardmanagement.repositories;

import com.processing.cardmanagement.exceptions.PanCollisionException;
import com.processing.cardmanagement.mappers.CardExpiryDateMapper;
import com.processing.cardmanagement.mappers.CardPersistenceMapperImpl;
import com.processing.cardmanagement.models.Card;
import com.processing.cardmanagement.models.CardStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.YearMonth;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({CardRepositoryPersistenceAdapter.class, CardExpiryDateMapper.class, CardPersistenceMapperImpl.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Testcontainers
class CardRepositoryIT {

    @Container
    @ServiceConnection
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @Autowired
    private CardRepository repository;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private TransactionTemplate transactions;

    @BeforeEach
    void clearCards() {
        transactions.executeWithoutResult(status ->
                jdbc.execute("TRUNCATE TABLE cards RESTART IDENTITY CASCADE"));
    }

    @Test
    void savesAndReadsAllCardFieldsAcrossTransactions() {
        Card card = newCard(uniquePan());

        transactions.executeWithoutResult(status -> repository.create(card));

        assertThat(findCard(card.pan())).contains(card);
    }

    @Test
    void rejectsDuplicateActivePanAndPreservesOriginalCard() {
        Card original = newCard(uniquePan());
        Card duplicate = newCard(original.pan());
        transactions.executeWithoutResult(status -> repository.create(original));

        assertThatThrownBy(() -> transactions.executeWithoutResult(status -> repository.create(duplicate)))
                .isInstanceOf(PanCollisionException.class);

        assertThat(findCard(original.pan())).contains(original);
    }

    private Optional<Card> findCard(String pan) {
        return transactions.execute(status -> repository.findByPan(pan));
    }

    @Test
    void reusesPanOfDeletedCardWhileRetainingItsRow() {
        Card original = newCard(uniquePan());
        Card replacement = newCard(original.pan());
        transactions.executeWithoutResult(status -> {
            repository.create(original);
            jdbc.update("UPDATE cards SET status = 'DELETED' WHERE id = ?", original.id());
        });

        transactions.executeWithoutResult(status -> repository.create(replacement));

        transactions.executeWithoutResult(status -> {
            assertThat(repository.findByPan(original.pan())).contains(replacement);
            assertThat(jdbc.queryForList("SELECT status FROM cards WHERE pan = ?", String.class, original.pan()))
                    .containsExactlyInAnyOrder("DELETED", "ACTIVE");
        });
    }

    private static Card newCard(String pan) {
        return new Card(UUID.randomUUID(), pan, "400000", "TEST CARDHOLDER", YearMonth.of(2030, 12),
                CardStatus.ACTIVE, "643", new BigDecimal("10000"), new BigDecimal("50000"),
                new BigDecimal("25000"), "ISS001", Instant.parse("2026-01-15T12:34:56Z"));
    }

    private static String uniquePan() {
        return String.format(Locale.ROOT, "400000%010d", ThreadLocalRandom.current().nextLong(10_000_000_000L));
    }
}
