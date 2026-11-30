package com.processing.transactionlogger.listener;

import com.processing.common.dto.transactionlogger.TransactionRequest;
import com.processing.common.dto.transactionlogger.TransactionStatus;
import com.processing.transactionlogger.config.RabbitMQConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Declarables;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(PoisonMessageDlqIT.DeadLetterTopology.class)
@Testcontainers
class PoisonMessageDlqIT {

    @Container
    @ServiceConnection
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @Container
    @ServiceConnection
    private static final RabbitMQContainer RABBIT = new RabbitMQContainer("rabbitmq:3.13-management")
            .withEnv("RABBITMQ_SERVER_ADDITIONAL_ERL_ARGS", "+S 2:2")
            .withTmpFs(Map.of("/var/lib/rabbitmq", "rw"))
            .waitingFor(Wait.forHttp("/api/overview")
                    .forPort(15672)
                    .withBasicCredentials("guest", "guest")
                    .withStartupTimeout(Duration.ofMinutes(2)));

    @Autowired
    private RabbitTemplate rabbit;

    @Autowired
    private RabbitAdmin admin;

    @Autowired
    private JdbcTemplate jdbc;

    @BeforeEach
    void clearDatabaseAndQueues() {
        jdbc.execute("TRUNCATE TABLE transactions RESTART IDENTITY CASCADE");
        admin.purgeQueue(RabbitMQConfig.QUEUE, false);
        admin.purgeQueue(RabbitMQConfig.DLQ_QUEUE, false);
    }

    @Test
    void deadLettersMalformedJsonAndConsumesTheFollowingTransaction() {
        byte[] malformedJson = "{\"stan\":".getBytes(StandardCharsets.UTF_8);
        String messageId = UUID.randomUUID().toString();
        rabbit.send(RabbitMQConfig.EXCHANGE, RabbitMQConfig.ROUTING_KEY, MessageBuilder.withBody(malformedJson)
                .setContentType(MessageProperties.CONTENT_TYPE_JSON)
                .setMessageId(messageId)
                .build());

        await().atMost(5, SECONDS).pollInterval(100, MILLISECONDS).untilAsserted(() -> {
            Message dead = rabbit.receive(RabbitMQConfig.DLQ_QUEUE);
            assertThat(dead).as("dead-lettered message").isNotNull();
            assertThat(dead.getBody()).isEqualTo(malformedJson);
            assertThat(dead.getMessageProperties().getMessageId()).isEqualTo(messageId);
            var deaths = dead.getMessageProperties().getXDeathHeader();
            assertThat(deaths).hasSize(1);
            assertThat(deaths.getFirst().get("queue").toString()).isEqualTo(RabbitMQConfig.QUEUE);
            assertThat(deaths.getFirst().get("reason").toString()).isEqualTo("rejected");
            assertThat(((Number) deaths.getFirst().get("count")).longValue()).isOne();
        });
        assertQueueEmpty(RabbitMQConfig.QUEUE);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM transactions", Long.class)).isZero();

        TransactionRequest valid = validTransaction();
        rabbit.convertAndSend(RabbitMQConfig.EXCHANGE, RabbitMQConfig.ROUTING_KEY, valid);

        await().atMost(5, SECONDS).pollInterval(100, MILLISECONDS).untilAsserted(() ->
                assertThat(jdbc.queryForList("SELECT stan FROM transactions WHERE rrn = ? AND status = 'APPROVED'",
                        String.class, valid.rrn())).containsExactly(valid.stan()));
        assertQueueEmpty(RabbitMQConfig.QUEUE);
        assertQueueEmpty(RabbitMQConfig.DLQ_QUEUE);
    }

    private void assertQueueEmpty(String queue) {
        var properties = admin.getQueueInfo(queue);
        assertThat(properties).as("queue %s", queue).isNotNull();
        assertThat(properties.getMessageCount()).isZero();
    }

    private static TransactionRequest validTransaction() {
        ThreadLocalRandom random = ThreadLocalRandom.current();
        Instant now = Instant.now();
        return new TransactionRequest(UUID.randomUUID(), "0100",
                String.format(Locale.ROOT, "%06d", random.nextInt(1_000_000)),
                String.format(Locale.ROOT, "%012d", random.nextLong(1_000_000_000_000L)),
                String.format(Locale.ROOT, "400000%010d", random.nextLong(10_000_000_000L)),
                "000000", new BigDecimal("1250"), "643", "TERM0001", "POS", "MERCH0000000002", "5045",
                "ACQ002", "ISS001", new BigDecimal("25"), TransactionStatus.APPROVED, null, "123456", 10, now, now);
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class DeadLetterTopology {

        @Bean
        Declarables transactionDeadLetterTopology() {
            DirectExchange exchange = new DirectExchange(RabbitMQConfig.DLX_EXCHANGE);
            Queue queue = QueueBuilder.durable(RabbitMQConfig.DLQ_QUEUE).ttl(60_000).build();
            return new Declarables(exchange, queue,
                    BindingBuilder.bind(queue).to(exchange).with(RabbitMQConfig.DLQ_ROUTING_KEY));
        }
    }
}
