package com.processing.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.client.WireMock;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import com.rabbitmq.client.GetResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.containers.output.Slf4jLogConsumer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.jsonResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@Testcontainers
class TransactionChainIT {

    private static final Network NETWORK = Network.newNetwork();
    private static final HttpClient HTTP = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int HTTP_PORT = 8080;
    private static final String EXCHANGE = "smp.transactions";
    private static final String ROUTING_KEY = "transaction.log";
    private static final String RABBIT_PASSWORD = "practice";
    private static final String BIN_PATH = "/api/bin/400000";
    private static final String FEE_PATH = "/api/simulator/merchant/fee";
    private static final BigDecimal AMOUNT = new BigDecimal("1250");
    private static final BigDecimal FEE = new BigDecimal("25");

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withNetwork(NETWORK)
            .withNetworkAliases("postgres")
            .withInitScript("create-service-schemas.sql");

    @Container
    private static final RabbitMQContainer RABBIT = new RabbitMQContainer("rabbitmq:3.13-management")
            .withAdminPassword(RABBIT_PASSWORD)
            .withEnv("RABBITMQ_SERVER_ADDITIONAL_ERL_ARGS", "+S 2:2")
            .withTmpFs(Map.of("/var/lib/rabbitmq", "rw"))
            .withNetwork(NETWORK)
            .withNetworkAliases("rabbit")
            .waitingFor(Wait.forHttp("/api/overview")
                    .forPort(15672)
                    .withBasicCredentials("guest", RABBIT_PASSWORD)
                    .withStartupTimeout(Duration.ofMinutes(2)))
            .dependsOn(POSTGRES);

    @Container
    private static final GenericContainer<?> WIREMOCK = new GenericContainer<>("wiremock/wiremock:3.13.2")
            .withNetwork(NETWORK)
            .withNetworkAliases("wiremock")
            .withExposedPorts(HTTP_PORT)
            .waitingFor(Wait.forHttp("/__admin/mappings"));

    @Container
    private static final GenericContainer<?> CARDS = service("card-management")
            .withEnv(databaseProperties("cards"))
            .withEnv(rabbitProperties())
            .dependsOn(POSTGRES, RABBIT);

    @Container
    private static final GenericContainer<?> AUTHORIZATION = service("authorization")
            .withEnv(databaseProperties("auth_service"))
            .withEnv("CARD_MGMT_URL", "http://card-management:8080")
            .withEnv("BIN_LOOKUP_URL", "http://wiremock:8080")
            .dependsOn(POSTGRES, CARDS, WIREMOCK);

    @Container
    private static final GenericContainer<?> LOGGER = service("transaction-logger")
            .withEnv(databaseProperties("logger"))
            .withEnv(rabbitProperties())
            .withEnv("SPRING_AMQP_DESERIALIZATION_TRUST_ALL", "true")
            .dependsOn(POSTGRES, RABBIT);

    @Container
    private static final GenericContainer<?> SWITCH = service("switch")
            .withEnv(rabbitProperties())
            .withEnv("AUTH_URL", "http://authorization:8080")
            .withEnv("LOGGER_URL", "http://transaction-logger:8080")
            .withEnv("MERCHANT_URL", "http://wiremock:8080")
            .dependsOn(RABBIT, AUTHORIZATION, LOGGER, WIREMOCK);

    private JdbcTemplate cardsDb;
    private JdbcTemplate authDb;
    private JdbcTemplate loggerDb;
    private WireMock stubs;

    @BeforeEach
    void resetDatabasesBrokerAndStubs() throws Exception {
        cardsDb = database("cards");
        authDb = database("auth_service");
        loggerDb = database("logger");
        cardsDb.execute("TRUNCATE TABLE cards, reservations, reservation_rollbacks, outbox_event RESTART IDENTITY CASCADE");
        authDb.execute("TRUNCATE TABLE limit_usage RESTART IDENTITY CASCADE");
        loggerDb.execute("TRUNCATE TABLE transactions RESTART IDENTITY CASCADE");

        try (Connection connection = openBrokerConnection(); Channel channel = connection.createChannel()) {
            channel.queuePurge("transaction-log");
            channel.queuePurge("transaction-log-dlq");
        }
        stubs = new WireMock(WIREMOCK.getHost(), WIREMOCK.getMappedPort(HTTP_PORT));
        stubs.resetMappings();
        stubs.resetRequests();

        JsonNode health = sendJson(requestTo(SWITCH, "/health").GET().build(), 200);
        assertThat(health.path("dependencies").path("authorization").asText()).isEqualTo("ok");
    }

    @Test
    void approvesPaymentAndCommitsLimitReservationAndTransactionLog() throws Exception {
        String pan = createCard();
        String stan = String.format(Locale.ROOT, "%06d", ThreadLocalRandom.current().nextInt(1_000_000));
        Instant transmissionTime = Instant.now();
        configureStubs(pan, stan);

        try (Connection connection = openBrokerConnection(); Channel channel = connection.createChannel()) {
            String observedQueue = channel.queueDeclare().getQueue();
            channel.queueBind(observedQueue, EXCHANGE, ROUTING_KEY);

            JsonNode result = postJson(SWITCH, "/api/internal/route", """
                    {"mti":"0100","stan":"%s","pan":"%s","processingCode":"000000","amount":%s,"currencyCode":"643",
                     "transmissionDateTime":"%s","terminalId":"TERM0001","terminalType":"POS",
                     "merchantId":"MERCH0000000002","mcc":"5045","acquirerId":"ACQ002"}
                    """.formatted(stan, pan, AMOUNT, transmissionTime), 200);

            assertThat(result.path("status").asText()).isEqualTo("APPROVED");
            assertThat(result.path("responseCode").asText()).isEqualTo("00");
            assertThat(result.path("stan").asText()).isEqualTo(stan);
            String rrn = result.path("rrn").asText();
            assertThat(rrn).matches("[0-9]{12}");

            await().atMost(5, SECONDS).pollInterval(100, MILLISECONDS).untilAsserted(() ->
                    assertLoggedTransaction(rrn, stan, pan));
            GetResponse published = channel.basicGet(observedQueue, true);
            assertThat(published).as("message routed to the broker at %s", ROUTING_KEY).isNotNull();
            assertThat(published.getEnvelope().getRoutingKey()).isEqualTo(ROUTING_KEY);
            assertThat(published.getBody()).isNotEmpty();
            assertThat(channel.basicGet(observedQueue, true)).isNull();

            assertLimitUsage(pan, transmissionTime);
            assertReservation(pan, rrn);
            stubs.verifyThat(1, getRequestedFor(urlEqualTo(BIN_PATH)));
            stubs.verifyThat(1, postRequestedFor(urlEqualTo(FEE_PATH))
                    .withRequestBody(matchingJsonPath("$.stan", equalTo(stan))));
        }
    }

    private String createCard() throws IOException, InterruptedException {
        JsonNode card = postJson(CARDS, "/api/cards", """
                {"bin":"400000","cardholderName":"TEST CARDHOLDER","currencyCode":"643",
                 "dailyLimit":10000,"monthlyLimit":50000,"initialBalance":25000}
                """, 201);
        assertThat(card.path("status").asText()).isEqualTo("ACTIVE");
        String pan = card.path("pan").asText();
        assertThat(pan).matches("400000[0-9]{10}");
        return pan;
    }

    private void configureStubs(String pan, String stan) {
        stubs.register(get(urlEqualTo(BIN_PATH)).willReturn(jsonResponse("""
                {"bin":"400000","issuerId":"ISS001","issuerName":"Test Bank"}
                """, 200)));
        stubs.register(post(urlEqualTo(FEE_PATH))
                .withRequestBody(matchingJsonPath("$.stan", equalTo(stan)))
                .withRequestBody(matchingJsonPath("$.pan", equalTo(pan)))
                .withRequestBody(matchingJsonPath("$.terminalId", equalTo("TERM0001")))
                .withRequestBody(matchingJsonPath("$.amount", equalTo(AMOUNT.toPlainString())))
                .willReturn(jsonResponse("{\"acquirerFee\":" + FEE.toPlainString() + "}", 200)));
    }

    private void assertLoggedTransaction(String rrn, String stan, String pan) {
        var rows = loggerDb.queryForList("""
                SELECT stan, pan, status, amount, acquiring_fee FROM transactions WHERE rrn = ?
                """, rrn);
        assertThat(rows).singleElement().satisfies(row -> {
            assertThat(row).containsEntry("stan", stan).containsEntry("pan", pan).containsEntry("status", "APPROVED");
            assertThat((BigDecimal) row.get("amount")).isEqualByComparingTo(AMOUNT);
            assertThat((BigDecimal) row.get("acquiring_fee")).isEqualByComparingTo(FEE);
        });
    }

    private void assertLimitUsage(String pan, Instant transmissionTime) {
        var rows = authDb.queryForList("""
                SELECT daily_amount, monthly_amount FROM limit_usage WHERE pan = ? AND usage_date = ?
                """, pan, transmissionTime.atOffset(ZoneOffset.UTC).toLocalDate());
        assertThat(rows).singleElement().satisfies(row -> {
            assertThat((BigDecimal) row.get("daily_amount")).isEqualByComparingTo(AMOUNT);
            assertThat((BigDecimal) row.get("monthly_amount")).isEqualByComparingTo(AMOUNT);
        });
    }

    private void assertReservation(String pan, String rrn) {
        var rows = cardsDb.queryForList("""
                SELECT status, reservation_amount FROM reservations WHERE rrn = ? AND pan = ?
                """, rrn, pan);
        assertThat(rows).singleElement().satisfies(row -> {
            assertThat(row).containsEntry("status", "RESERVED");
            assertThat((BigDecimal) row.get("reservation_amount")).isEqualByComparingTo(AMOUNT);
        });
    }

    private static JsonNode postJson(GenericContainer<?> service, String path, String body, int expectedStatus)
            throws IOException, InterruptedException {
        HttpRequest request = requestTo(service, path)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        return sendJson(request, expectedStatus);
    }

    private static HttpRequest.Builder requestTo(GenericContainer<?> service, String path) {
        URI uri = URI.create("http://%s:%d%s".formatted(service.getHost(), service.getMappedPort(HTTP_PORT), path));
        return HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(15));
    }

    private static JsonNode sendJson(HttpRequest request, int expectedStatus) throws IOException, InterruptedException {
        HttpResponse<String> response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as("%s %s returned %s", request.method(), request.uri().getPath(), response.body())
                .isEqualTo(expectedStatus);
        return JSON.readTree(response.body());
    }

    private static Connection openBrokerConnection() throws Exception {
        ConnectionFactory factory = new ConnectionFactory();
        factory.setHost(RABBIT.getHost());
        factory.setPort(RABBIT.getAmqpPort());
        factory.setUsername(RABBIT.getAdminUsername());
        factory.setPassword(RABBIT.getAdminPassword());
        return factory.newConnection();
    }

    private static JdbcTemplate database(String schema) {
        String jdbcUrl = POSTGRES.getJdbcUrl();
        String separator = jdbcUrl.contains("?") ? "&" : "?";
        return new JdbcTemplate(new DriverManagerDataSource(jdbcUrl + separator + "currentSchema=" + schema,
                POSTGRES.getUsername(), POSTGRES.getPassword()));
    }

    private static Map<String, String> databaseProperties(String schema) {
        return Map.of("SPRING_DATASOURCE_URL",
                "jdbc:postgresql://postgres:5432/" + POSTGRES.getDatabaseName() + "?currentSchema=" + schema,
                "SPRING_DATASOURCE_USERNAME", POSTGRES.getUsername(),
                "SPRING_DATASOURCE_PASSWORD", POSTGRES.getPassword(),
                "SPRING_FLYWAY_DEFAULT_SCHEMA", schema);
    }

    private static Map<String, String> rabbitProperties() {
        return Map.of("SPRING_RABBITMQ_HOST", "rabbit",
                "SPRING_RABBITMQ_USERNAME", RABBIT.getAdminUsername(),
                "SPRING_RABBITMQ_PASSWORD", RABBIT.getAdminPassword());
    }

    private static GenericContainer<?> service(String name) {
        String jar = name + "-" + System.getProperty("services.version") + ".jar";
        Path artifact = Path.of(System.getProperty("services.dir"), name, "target", jar);
        return new GenericContainer<>("eclipse-temurin:21-jre")
                .withNetwork(NETWORK)
                .withNetworkAliases(name)
                .withExposedPorts(HTTP_PORT)
                .withLogConsumer(new Slf4jLogConsumer(LoggerFactory.getLogger(TransactionChainIT.class)).withPrefix(name))
                .withEnv("SERVER_PORT", Integer.toString(HTTP_PORT))
                .withEnv("JAVA_TOOL_OPTIONS", "-Xmx256m -XX:ActiveProcessorCount=2 -XX:TieredStopAtLevel=1")
                .withCopyFileToContainer(MountableFile.forHostPath(artifact.toAbsolutePath().normalize()), "/service.jar")
                .withCommand("java", "-jar", "/service.jar")
                .waitingFor(Wait.forHttp("/actuator/health").withStartupTimeout(Duration.ofMinutes(2)));
    }
}
