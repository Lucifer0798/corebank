package com.corebank.testcontainers;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.equalTo;

import com.corebank.grpc.proto.AccountQueryServiceGrpc;
import com.corebank.account.repository.AccountRepository;
import com.corebank.account.service.AccountService;
import com.corebank.account.service.InterestRunner;
import com.corebank.account.service.InterestService;
import com.corebank.customer.service.CustomerService;
import com.corebank.notification.repository.NotificationRepository;
import com.corebank.search.SearchIndexInitializer;
import com.corebank.grpc.proto.GetAccountRequest;
import com.corebank.grpc.proto.GetTransactionRequest;
import com.corebank.grpc.proto.ListCustomerAccountsRequest;
import com.corebank.grpc.proto.ListCustomerAccountsResponse;
import com.corebank.grpc.proto.StatementLine;
import com.corebank.grpc.proto.StreamStatementRequest;
import com.corebank.grpc.proto.TransactionQueryServiceGrpc;
import com.redis.testcontainers.RedisContainer;
import io.grpc.ClientInterceptor;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.MetadataUtils;
import io.restassured.RestAssured;
import io.restassured.http.ContentType;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.opensearch.client.opensearch.OpenSearchClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/**
 * The counterpart to {@code CoreBankApiIntegrationTest}: that suite injects a fake JWT and
 * lets Redis/Kafka be absent, deliberately, so it never needs a live IdP or broker. Real
 * PostgreSQL, Keycloak, Redis and Kafka run here instead, because four real bugs during Phase
 * 2 and 3 -- Keycloak's access token missing {@code sub}, Redis's polymorphic serializer
 * throwing on a cross-caller cache read, Kafka's producer blocking a request thread for 60s,
 * and Tempo binding a receiver to {@code 127.0.0.1} -- were only ever visible against the
 * genuinely running stack. This suite exists so that class of bug gets caught by {@code mvn
 * test}, not by manually curling a container weeks later.
 *
 * <p>Slow and heavy on purpose (container startup dominates the runtime), so it stays out of
 * the everyday {@code CoreBankApiIntegrationTest} loop rather than replacing it.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(org.junit.jupiter.api.MethodOrderer.OrderAnnotation.class)
class CoreBankTestcontainersIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine")
            .withDatabaseName("corebank")
            .withUsername("corebank")
            .withPassword("corebank");

    @Container
    static final RedisContainer REDIS = new RedisContainer(DockerImageName.parse("redis:8.8-alpine"));

    @Container
    static final KafkaContainer KAFKA = new KafkaContainer(DockerImageName.parse("apache/kafka:4.3.1"));

    /**
     * A plain container rather than the dasniko convenience wrapper, so the exact startup
     * command matches compose.yaml's precisely rather than trusting a third-party module's
     * interpretation of it. The real {@code keycloak/corebank-realm.json} is mounted directly
     * (no copy to keep in sync) via {@code MountableFile.forHostPath}, resolved relative to the
     * Maven working directory.
     *
     * <p>{@code KC_HOSTNAME} is deliberately left unset here, unlike compose.yaml's fixed value:
     * Testcontainers assigns a random host port per run, so there is no fixed URL to pin it to.
     * Left unset, Keycloak computes each token's issuer from the request's own Host header --
     * fine here because both the test's token requests and the app's own validation hit the
     * same container through the same mapped host:port.
     */
    @Container
    static final GenericContainer<?> OPENSEARCH = new GenericContainer<>(
            DockerImageName.parse("opensearchproject/opensearch:2.19.1"))
            .withEnv("discovery.type", "single-node")
            .withEnv("DISABLE_SECURITY_PLUGIN", "true")
            .withEnv("OPENSEARCH_JAVA_OPTS", "-Xms512m -Xmx512m")
            .withExposedPorts(9200)
            .waitingFor(Wait.forHttp("/_cluster/health")
                    .forStatusCode(200)
                    .withStartupTimeout(Duration.ofMinutes(2)));

    @Container
    static final GenericContainer<?> KEYCLOAK = new GenericContainer<>(
            DockerImageName.parse("quay.io/keycloak/keycloak:26.7.2"))
            .withCommand("start-dev", "--import-realm")
            .withEnv("KEYCLOAK_ADMIN", "admin")
            .withEnv("KEYCLOAK_ADMIN_PASSWORD", "admin")
            .withEnv("KC_HTTP_ENABLED", "true")
            .withCopyFileToContainer(
                    MountableFile.forHostPath("keycloak/corebank-realm.json"),
                    "/opt/keycloak/data/import/corebank-realm.json")
            .withExposedPorts(8080)
            .waitingFor(Wait.forHttp("/realms/corebank/.well-known/openid-configuration")
                    .forStatusCode(200)
                    // 2 minutes was not enough: a cold "start-dev" pays for Quarkus augmentation
                    // (~50s) plus Liquibase schema init on top of realm import, observed taking
                    // ~130s+ total on this machine.
                    .withStartupTimeout(Duration.ofMinutes(5)));

    /**
     * With {@code @TestInstance(PER_CLASS)}, JUnit creates the test instance -- which triggers
     * Spring's context loading and {@code @DynamicPropertySource} -- via a
     * {@code TestInstancePostProcessor}, and that runs *before* {@code @Testcontainers}' own
     * {@code @BeforeAll} container-start callback. Left alone, {@code properties()} below reads
     * {@code getMappedPort()} on containers that haven't started yet. Starting them here, in a
     * static initializer, sidesteps the ordering entirely: it runs at class-load time, ahead of
     * both callbacks.
     */
    static {
        org.testcontainers.lifecycle.Startables.deepStart(POSTGRES, REDIS, KAFKA, KEYCLOAK, OPENSEARCH).join();
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        // src/test/resources/application.yml sits earlier on the test classpath than
        // src/main/resources/application.yml, and Spring Boot loads a single classpath:application.yml
        // rather than merging both -- so every property the main file sets and the test file
        // doesn't repeat (H2 driver, StringSerializer-by-default producer values) silently reverts
        // to the test/default value here. Both overrides below exist for that reason, not because
        // this test's own config disagrees with production's.
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");

        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));

        registry.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
        // The mocked-JWT suite switches topic creation off, having no broker. This one has a real
        // broker and needs the topics KafkaTopicConfig declares: left to Kafka's auto-create on
        // first send, they would get the broker's default of one partition, not three.
        registry.add("spring.kafka.admin.auto-create", () -> "true");
        // No producer value-serializer override needed here (unlike an earlier phase, before the
        // outbox existed): src/test/resources/application.yml now sets StringSerializer directly,
        // matching main's own default, because the producer only ever sends pre-serialized JSON
        // strings written by OutboxEventWriter -- see KafkaProducerConfig. Overriding it to
        // JacksonJsonSerializer here, as this suite once needed to when the producer sent typed
        // objects directly, would now be wrong: Jackson would try to re-serialize an already-JSON
        // String, not encode a POJO.
        //
        // No consumer-side deserializer override needed either (same reasoning): every
        // @KafkaListener now names an explicit, per-type containerFactory from
        // KafkaConsumerConfig instead of relying on the shared default consumer config, so
        // there's nothing here left to shadow. Setting spring.kafka.consumer.value-deserializer
        // here as well as those factories' own deserializer instances is exactly the
        // "not both" combination KafkaConsumerConfig's own comment warns about -- confirmed by
        // this suite failing to start with that exact IllegalStateException before this line was
        // removed.

        registry.add("corebank.search.opensearch-uri",
                () -> "http://" + OPENSEARCH.getHost() + ":" + OPENSEARCH.getMappedPort(9200));

        // The mocked-JWT suite's default (src/test/resources/application.yml) turns OutboxRelay
        // off entirely, since that suite has no real broker for it to reach. This one does.
        registry.add("corebank.outbox.relay-enabled", () -> "true");

        // The production limits rather than the mocked-JWT suite's generous ones, so that
        // simultaneousDebitsDoNotOutrunTheDailyLimit races against the real ceiling. Every other
        // test here moves a few hundred rupees at most.
        registry.add("corebank.limits.daily-debit-limit", () -> "200000.00");
        registry.add("corebank.limits.single-transaction-limit", () -> "100000.00");

        // A fixed port rather than 0: Spring gRPC exposes no @LocalServerPort equivalent to read
        // a randomly-bound one back from, so the test has to know the number in advance. Well
        // outside the range compose.yaml and the app's own defaults use, to avoid colliding with
        // a locally running stack.
        registry.add("spring.grpc.server.port", () -> GRPC_TEST_PORT);

        String issuer = keycloakBaseUrl() + "/realms/corebank";
        registry.add("spring.security.oauth2.resourceserver.jwt.issuer-uri", () -> issuer);
        registry.add("spring.security.oauth2.resourceserver.jwt.jwk-set-uri",
                () -> issuer + "/protocol/openid-connect/certs");
    }

    private static String keycloakBaseUrl() {
        return "http://" + KEYCLOAK.getHost() + ":" + KEYCLOAK.getMappedPort(8080);
    }

    private static final int GRPC_TEST_PORT = 19091;

    @LocalServerPort
    private int port;

    @Autowired
    private OpenSearchClient openSearchClient;

    @Autowired
    private SearchIndexInitializer searchIndexInitializer;

    @Autowired
    private NotificationRepository notificationRepository;

    @Autowired
    private InterestService interestService;

    @Autowired
    private AccountRepository accountRepository;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private AccountService accountService;

    @Autowired
    private CustomerService customerService;

    @Autowired
    private MeterRegistry meterRegistry;

    @Autowired
    private com.corebank.idempotency.IdempotencyService idempotencyService;

    @Autowired
    private com.corebank.retention.RetentionService retentionService;

    @Autowired
    private com.corebank.transaction.service.TransactionService transactionService;

    @Autowired
    private org.springframework.transaction.PlatformTransactionManager transactionManager;

    private String tellerToken;
    private String adminToken;
    private String customerToken;

    @BeforeEach
    void setUp() {
        RestAssured.baseURI = "http://localhost:" + port;
        RestAssured.basePath = "/api/v1";
        if (tellerToken == null) {
            tellerToken = tokenFor("teller1", "Teller#2025");
            adminToken = tokenFor("admin", "ChangeMe#2025!");
            customerToken = tokenFor("asha", "Customer#2025");
        }
    }

    private String tokenFor(String username, String password) {
        return given()
                .baseUri(keycloakBaseUrl())
                .basePath("/realms/corebank/protocol/openid-connect/token")
                .contentType(ContentType.URLENC)
                .formParam("grant_type", "password")
                .formParam("client_id", "corebank-web")
                .formParam("username", username)
                .formParam("password", password)
                .post()
                .then().statusCode(200)
                .extract().path("access_token");
    }

    @Test
    @Order(1)
    @DisplayName("a real Keycloak-issued token authenticates and carries a usable sub claim")
    void realKeycloakTokenWorks() {
        given().header("Authorization", "Bearer " + tellerToken)
                .when().get("/customers")
                .then().statusCode(200);
    }

    @Test
    @Order(2)
    @DisplayName("the full deposit flow works against real Postgres, real Redis and real Kafka together")
    void fullFlowAgainstRealInfrastructure() {
        String customerId = given()
                .header("Authorization", "Bearer " + tellerToken)
                .contentType(ContentType.JSON)
                .body(Map.of(
                        "firstName", "Testcontainers",
                        "lastName", "Verification",
                        "email", "tc-" + UUID.randomUUID() + "@example.com",
                        "dateOfBirth", "1990-01-01"))
                .post("/customers")
                .then().statusCode(201)
                .extract().path("id");

        given().header("Authorization", "Bearer " + adminToken)
                .contentType(ContentType.JSON)
                .body(Map.of("kycStatus", "VERIFIED"))
                .patch("/customers/{id}/kyc", customerId)
                .then().statusCode(200);

        String accountId = given()
                .header("Authorization", "Bearer " + tellerToken)
                .contentType(ContentType.JSON)
                .body(Map.of("customerId", customerId, "accountType", "SAVINGS"))
                .post("/accounts")
                .then().statusCode(201)
                .extract().path("id");

        // First read: populates the real Redis cache. This is exactly the sequence that hid a
        // ClassCastException in Phase 3 -- it only ever surfaced on a read by someone other than
        // whoever populated the entry, which a single-caller test cannot reproduce.
        given().header("Authorization", "Bearer " + tellerToken)
                .get("/accounts/{id}", accountId)
                .then().statusCode(200).body("balance", equalTo(0.00f));

        given().header("Authorization", "Bearer " + adminToken)
                .header("Idempotency-Key", "tc-deposit-" + UUID.randomUUID())
                .contentType(ContentType.JSON)
                .body(Map.of("amount", 500.00, "description", "Testcontainers deposit"))
                .post("/accounts/{id}/deposits", accountId)
                .then().statusCode(201).body("legs[1].balanceAfter", equalTo(500.00f));

        // Second read, by a *different* token than the one that populated the cache entry --
        // the case the mocked test suite structurally cannot exercise, since it never runs a
        // real Redis at all.
        given().header("Authorization", "Bearer " + adminToken)
                .get("/accounts/{id}", accountId)
                .then().statusCode(200).body("balance", equalTo(500.00f));
    }

    @Test
    @Order(3)
    @DisplayName("both topics exist with the partitions KafkaTopicConfig declares, not the broker's default")
    void topicsHaveTheDeclaredPartitions() throws Exception {
        // By now Order(2) has published to both, so a topic nobody created up front would exist
        // anyway, made by the broker's auto-create with a single partition. Three is what lets each
        // listener's three consumer threads share the work.
        try (var admin = org.apache.kafka.clients.admin.Admin.create(Map.<String, Object>of(
                org.apache.kafka.clients.admin.AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers()))) {
            var topics = admin.describeTopics(List.of(
                            com.corebank.transaction.messaging.TransactionEventPublisher.TOPIC,
                            com.corebank.customer.messaging.CustomerEventPublisher.TOPIC))
                    .allTopicNames().get(30, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(topics.values()).hasSize(2).allSatisfy(topic -> assertThat(topic.partitions())
                    .as(topic.name()).hasSize(com.corebank.config.KafkaTopicConfig.PARTITIONS));
        }
    }

    @Test
    @Order(3)
    @DisplayName("a posted transaction is actually published to and consumed from a real Kafka broker")
    void kafkaEventRoundTrip() {
        // The application's own listeners already consumed this posting as a side effect of the
        // previous test; a fresh consumer proves the message really landed on the real broker
        // rather than trusting that side effect alone. Order(10) proves the notification
        // consumer's side end to end.
        try (var consumer = new org.apache.kafka.clients.consumer.KafkaConsumer<String, String>(Map.of(
                org.apache.kafka.clients.consumer.ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers(),
                org.apache.kafka.clients.consumer.ConsumerConfig.GROUP_ID_CONFIG, "tc-verify-" + UUID.randomUUID(),
                org.apache.kafka.clients.consumer.ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest",
                org.apache.kafka.clients.consumer.ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG,
                "org.apache.kafka.common.serialization.StringDeserializer",
                org.apache.kafka.clients.consumer.ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG,
                "org.apache.kafka.common.serialization.StringDeserializer"))) {
            consumer.subscribe(List.of("corebank.transactions.posted"));
            var records = await().atMost(Duration.ofSeconds(10))
                    .until(() -> consumer.poll(Duration.ofMillis(500)),
                            polled -> polled.count() > 0);
            assertThat(records.count()).isPositive();
        }
    }

    @Test
    @Order(4)
    @DisplayName("a new customer and its deposit both become searchable via real OpenSearch")
    void searchIndexingRoundTrip() {
        // A fresh customer/deposit rather than reusing Order(2)'s: distinctive names make the
        // search assertions unambiguous, and this test's whole point -- that Kafka-driven
        // indexing actually reaches a real OpenSearch, not a mock -- doesn't depend on anything
        // Order(2) set up.
        String uniqueLastName = "Opensearch" + UUID.randomUUID().toString().substring(0, 8);
        String customerId = given()
                .header("Authorization", "Bearer " + tellerToken)
                .contentType(ContentType.JSON)
                .body(Map.of(
                        "firstName", "Search",
                        "lastName", uniqueLastName,
                        "email", "tc-search-" + UUID.randomUUID() + "@example.com",
                        "dateOfBirth", "1990-01-01"))
                .post("/customers")
                .then().statusCode(201)
                .extract().path("id");

        // A customer is indexed on create already (CustomerSearchIndexer), so no KYC step is
        // needed just to prove indexing works -- search is a read projection of the customer
        // record, not gated on KYC the way opening an account is.
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() ->
                given().header("Authorization", "Bearer " + tellerToken)
                        .queryParam("q", uniqueLastName)
                        .get("/search/customers")
                        .then().statusCode(200)
                        .body("totalHits", equalTo(1))
                        .body("hits[0].lastName", equalTo(uniqueLastName)));

        given().header("Authorization", "Bearer " + adminToken)
                .contentType(ContentType.JSON)
                .body(Map.of("kycStatus", "VERIFIED"))
                .patch("/customers/{id}/kyc", customerId)
                .then().statusCode(200);

        String accountId = given()
                .header("Authorization", "Bearer " + tellerToken)
                .contentType(ContentType.JSON)
                .body(Map.of("customerId", customerId, "accountType", "SAVINGS"))
                .post("/accounts")
                .then().statusCode(201)
                .extract().path("id");

        String uniqueDescription = "tc-search-marker-" + UUID.randomUUID();
        given().header("Authorization", "Bearer " + tellerToken)
                .header("Idempotency-Key", "tc-search-deposit-" + UUID.randomUUID())
                .contentType(ContentType.JSON)
                .body(Map.of("amount", 750.00, "description", uniqueDescription))
                .post("/accounts/{id}/deposits", accountId)
                .then().statusCode(201);

        await().atMost(Duration.ofSeconds(15)).untilAsserted(() ->
                given().header("Authorization", "Bearer " + tellerToken)
                        .queryParam("q", uniqueDescription)
                        .get("/search/transactions")
                        .then().statusCode(200)
                        .body("totalHits", equalTo(1))
                        .body("hits[0].description", equalTo(uniqueDescription))
                        .body("hits[0].amount", equalTo(750.00f)));
    }

    @Test
    @Order(5)
    @DisplayName("the gRPC surface serves the same data as REST, over a real channel with a real token")
    void grpcReadsMatchRest() {
        // Set up over REST, read back over gRPC: the point of the assertion is that both
        // surfaces are views of one service layer, so the numbers have to agree exactly --
        // including the BigDecimal amounts, which proto3 carries as strings precisely so they
        // survive the trip without going through a double.
        String customerId = given()
                .header("Authorization", "Bearer " + tellerToken)
                .contentType(ContentType.JSON)
                .body(Map.of(
                        "firstName", "Grpc",
                        "lastName", "Verification",
                        "email", "tc-grpc-" + UUID.randomUUID() + "@example.com",
                        "dateOfBirth", "1990-01-01"))
                .post("/customers")
                .then().statusCode(201)
                .extract().path("id");

        given().header("Authorization", "Bearer " + adminToken)
                .contentType(ContentType.JSON)
                .body(Map.of("kycStatus", "VERIFIED"))
                .patch("/customers/{id}/kyc", customerId)
                .then().statusCode(200);

        String accountId = given()
                .header("Authorization", "Bearer " + tellerToken)
                .contentType(ContentType.JSON)
                .body(Map.of("customerId", customerId, "accountType", "SAVINGS"))
                .post("/accounts")
                .then().statusCode(201)
                .extract().path("id");

        String depositReference = given().header("Authorization", "Bearer " + tellerToken)
                .header("Idempotency-Key", "tc-grpc-deposit-" + UUID.randomUUID())
                .contentType(ContentType.JSON)
                .body(Map.of("amount", 1234.56, "description", "gRPC verification deposit"))
                .post("/accounts/{id}/deposits", accountId)
                .then().statusCode(201)
                .extract().path("reference");

        ManagedChannel channel = ManagedChannelBuilder
                .forAddress("localhost", GRPC_TEST_PORT)
                .usePlaintext()
                .build();
        try {
            AccountQueryServiceGrpc.AccountQueryServiceBlockingStub accounts =
                    AccountQueryServiceGrpc.newBlockingStub(channel).withInterceptors(bearer(tellerToken));
            TransactionQueryServiceGrpc.TransactionQueryServiceBlockingStub transactions =
                    TransactionQueryServiceGrpc.newBlockingStub(channel).withInterceptors(bearer(tellerToken));

            com.corebank.grpc.proto.Account account = accounts.getAccount(
                    GetAccountRequest.newBuilder().setAccountId(accountId).build());
            assertThat(account.getId()).isEqualTo(accountId);
            assertThat(account.getBalance()).isEqualTo("1234.56");
            assertThat(account.getCustomerId()).isEqualTo(customerId);
            // proto3 has no null: an account that is still open reports "" here, not a missing field.
            assertThat(account.getClosedAt()).isEmpty();

            // page/size both left unset (proto3 zero value): the server fills in page 0, its
            // own default size, exactly like an unset REST query param would.
            ListCustomerAccountsResponse owned = accounts.listCustomerAccounts(
                    ListCustomerAccountsRequest.newBuilder().setCustomerId(customerId).build());
            assertThat(owned.getAccountsList()).hasSize(1);
            assertThat(owned.getAccounts(0).getAccountNumber()).isEqualTo(account.getAccountNumber());
            assertThat(owned.getTotalElements()).isEqualTo(1);
            assertThat(owned.getPage()).isZero();
            assertThat(owned.getLast()).isTrue();

            // An explicit, deliberately tiny page size proves paging actually narrows the result
            // set rather than the field being ignored -- this customer has one account, so
            // asking for zero of them should come back empty but still report the real total.
            ListCustomerAccountsResponse emptyPage = accounts.listCustomerAccounts(
                    ListCustomerAccountsRequest.newBuilder().setCustomerId(customerId).setSize(1).setPage(1).build());
            assertThat(emptyPage.getAccountsList()).isEmpty();
            assertThat(emptyPage.getTotalElements()).isEqualTo(1);

            // The server-streaming RPC: the deposit produced exactly one leg on this account.
            List<StatementLine> statement = new java.util.ArrayList<>();
            transactions.streamStatement(
                            StreamStatementRequest.newBuilder().setAccountId(accountId).build())
                    .forEachRemaining(statement::add);
            assertThat(statement).hasSize(1);
            assertThat(statement.getFirst().getSignedAmount()).isEqualTo("1234.56");
            assertThat(statement.getFirst().getBalanceAfter()).isEqualTo("1234.56");

            // Auth is genuinely enforced on this surface, not just on REST: no token at all is
            // rejected before any service method runs.
            AccountQueryServiceGrpc.AccountQueryServiceBlockingStub anonymous =
                    AccountQueryServiceGrpc.newBlockingStub(channel);
            assertThatThrownBy(() -> anonymous.getAccount(
                    GetAccountRequest.newBuilder().setAccountId(accountId).build()))
                    .isInstanceOf(StatusRuntimeException.class)
                    .satisfies(ex -> assertThat(((StatusRuntimeException) ex).getStatus().getCode())
                            .isEqualTo(Status.Code.UNAUTHENTICATED));

            // A malformed id is INVALID_ARGUMENT, not an opaque UNKNOWN -- the reason
            // AccountQueryGrpcService checks ownership in code rather than in a SpEL expression.
            assertThatThrownBy(() -> accounts.getAccount(
                    GetAccountRequest.newBuilder().setAccountId("not-a-uuid").build()))
                    .isInstanceOf(StatusRuntimeException.class)
                    .satisfies(ex -> assertThat(((StatusRuntimeException) ex).getStatus().getCode())
                            .isEqualTo(Status.Code.INVALID_ARGUMENT));

            // And a genuine miss maps onto NOT_FOUND via GrpcExceptionInterceptor, matching the
            // REST surface's 404 rather than collapsing to INTERNAL.
            assertThatThrownBy(() -> accounts.getAccount(
                    GetAccountRequest.newBuilder().setAccountId(UUID.randomUUID().toString()).build()))
                    .isInstanceOf(StatusRuntimeException.class)
                    .satisfies(ex -> assertThat(((StatusRuntimeException) ex).getStatus().getCode())
                            .isEqualTo(Status.Code.NOT_FOUND));

            // getTransaction is the one RPC in this package gated by @PreAuthorize rather than a
            // manual AccountSecurity check (see TransactionQueryGrpcService's own javadoc), and
            // until now nothing exercised it at all -- meaning a future change to how @GrpcService
            // beans get proxied could have silently disabled this check with nothing here to
            // notice. Proves both directions: a valid TELLER token succeeds and gets the real
            // transaction back, and a validly-authenticated but wrongly-roled CUSTOMER token is
            // rejected, not just an unauthenticated one (already covered above for the sibling
            // service) -- the thing actually worth proving is that hasAnyRole(...) itself gets
            // evaluated, not just that some auth is required.
            com.corebank.grpc.proto.Transaction transaction = transactions.getTransaction(
                    GetTransactionRequest.newBuilder().setReference(depositReference).build());
            assertThat(transaction.getReference()).isEqualTo(depositReference);
            assertThat(transaction.getAmount()).isEqualTo("1234.56");

            TransactionQueryServiceGrpc.TransactionQueryServiceBlockingStub asCustomer =
                    TransactionQueryServiceGrpc.newBlockingStub(channel).withInterceptors(bearer(customerToken));
            assertThatThrownBy(() -> asCustomer.getTransaction(
                    GetTransactionRequest.newBuilder().setReference(depositReference).build()))
                    .isInstanceOf(StatusRuntimeException.class)
                    .satisfies(ex -> assertThat(((StatusRuntimeException) ex).getStatus().getCode())
                            .isEqualTo(Status.Code.PERMISSION_DENIED));
        } finally {
            channel.shutdownNow();
        }
    }

    @Test
    @Order(6)
    @DisplayName("losing the OpenSearch index does not lose existing customers from search permanently")
    void searchIndexBackfillsExistingDataAfterIndexLoss() {
        // A customer that exists in Postgres -- and, via the live Kafka path Order(4) already
        // proved -- was indexed normally before anything below simulates the index being lost.
        String uniqueLastName = "Backfill" + UUID.randomUUID().toString().substring(0, 8);
        given().header("Authorization", "Bearer " + tellerToken)
                .contentType(ContentType.JSON)
                .body(Map.of(
                        "firstName", "Search",
                        "lastName", uniqueLastName,
                        "email", "tc-backfill-" + UUID.randomUUID() + "@example.com",
                        "dateOfBirth", "1990-01-01"))
                .post("/customers")
                .then().statusCode(201);

        await().atMost(Duration.ofSeconds(15)).untilAsserted(() ->
                given().header("Authorization", "Bearer " + tellerToken)
                        .queryParam("q", uniqueLastName)
                        .get("/search/customers")
                        .then().statusCode(200)
                        .body("totalHits", equalTo(1)));

        // Simulate the whole index being lost -- a wiped volume, a fresh environment, an index
        // dropped by hand -- rather than just this one document going missing.
        try {
            openSearchClient.indices().delete(d -> d.index("corebank-customers"));
        } catch (java.io.IOException e) {
            throw new RuntimeException(e);
        }
        // Querying an index that does not exist is a clean 503, not zero hits or a bare 500 --
        // see SearchService's OpenSearchException handling.
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                given().header("Authorization", "Bearer " + tellerToken)
                        .queryParam("q", uniqueLastName)
                        .get("/search/customers")
                        .then().statusCode(503)
                        .body("code", equalTo("SEARCH_UNAVAILABLE")));

        // The same startup logic that created the index the first time, re-run by hand here
        // rather than restarting the whole application: it has no way to tell "the index is
        // gone because the app just booted for the first time" apart from "the index is gone
        // because a real restart would find it gone too" -- so calling it again is exactly what
        // a real restart against a wiped OpenSearch volume would do.
        searchIndexInitializer.ensureIndices();

        await().atMost(Duration.ofSeconds(15)).untilAsserted(() ->
                given().header("Authorization", "Bearer " + tellerToken)
                        .queryParam("q", uniqueLastName)
                        .get("/search/customers")
                        .then().statusCode(200)
                        .body("totalHits", equalTo(1))
                        .body("hits[0].lastName", equalTo(uniqueLastName)));
    }

    @Test
    @Order(7)
    @DisplayName("customer search matches a customer number by substring, regardless of case")
    void customerSearchMatchesPartialCustomerNumber() {
        String uniqueLastName = "NumberSearch" + UUID.randomUUID().toString().substring(0, 8);
        String customerNumber = given().header("Authorization", "Bearer " + tellerToken)
                .contentType(ContentType.JSON)
                .body(Map.of(
                        "firstName", "Search",
                        "lastName", uniqueLastName,
                        "email", "tc-number-" + UUID.randomUUID() + "@example.com",
                        "dateOfBirth", "1990-01-01"))
                .post("/customers")
                .then().statusCode(201)
                .extract().path("customerNumber");

        // A middle slice of the digits, lower-cased: neither the full value nor its original case,
        // which a keyword-mapped field folded into a plain multi_match would have required.
        String partialLowercase = customerNumber.substring(2, customerNumber.length() - 2).toLowerCase();

        await().atMost(Duration.ofSeconds(15)).untilAsserted(() ->
                given().header("Authorization", "Bearer " + tellerToken)
                        .queryParam("q", partialLowercase)
                        .get("/search/customers")
                        .then().statusCode(200)
                        .body("hits.customerNumber", org.hamcrest.Matchers.hasItem(customerNumber)));
    }

    @Test
    @Order(8)
    @DisplayName("linking a customer identity publishes a change event, like every other customer mutation")
    void linkingIdentityPublishesChangeEvent() {
        // create() and updateKyc() both publish CustomerChangedEvent; linkIdentity() didn't --
        // an oversight nothing caught, since nothing in this suite (or CoreBankApiIntegrationTest,
        // which only checks the REST response shape) ever subscribed to the real topic to look.
        String customerId = given().header("Authorization", "Bearer " + tellerToken)
                .contentType(ContentType.JSON)
                .body(Map.of(
                        "firstName", "Identity",
                        "lastName", "Publish" + UUID.randomUUID().toString().substring(0, 8),
                        "email", "tc-identity-" + UUID.randomUUID() + "@example.com",
                        "dateOfBirth", "1990-01-01"))
                .post("/customers")
                .then().statusCode(201)
                .extract().path("id");

        given().header("Authorization", "Bearer " + tellerToken)
                .contentType(ContentType.JSON)
                .body(Map.of("keycloakSubject", UUID.randomUUID().toString()))
                .patch("/customers/{id}/identity", customerId)
                .then().statusCode(200)
                .body("identityLinked", equalTo(true));

        try (var consumer = new org.apache.kafka.clients.consumer.KafkaConsumer<String, String>(Map.of(
                org.apache.kafka.clients.consumer.ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers(),
                org.apache.kafka.clients.consumer.ConsumerConfig.GROUP_ID_CONFIG, "tc-verify-identity-" + UUID.randomUUID(),
                org.apache.kafka.clients.consumer.ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest",
                org.apache.kafka.clients.consumer.ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG,
                "org.apache.kafka.common.serialization.StringDeserializer",
                org.apache.kafka.clients.consumer.ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG,
                "org.apache.kafka.common.serialization.StringDeserializer"))) {
            consumer.subscribe(List.of("corebank.customers.changed"));
            var found = await().atMost(Duration.ofSeconds(15))
                    .until(() -> {
                        for (var record : consumer.poll(Duration.ofMillis(500))) {
                            if (record.key().equals(customerId)) {
                                return record;
                            }
                        }
                        return null;
                    }, r -> r != null);
            assertThat(found.value()).contains(customerId);
        }
    }

    @Test
    @Order(9)
    @DisplayName("concurrent deposits to the same account don't lose an update")
    void concurrentDepositsDoNotLoseAnUpdate() throws Exception {
        // TransactionService's own comment promises accounts are "always loaded with a row lock",
        // and AccountService.requireForUpdate backs that with a real PESSIMISTIC_WRITE query --
        // but nothing had ever proven that under real concurrency. If that lock were ever
        // accidentally weakened (findById swapped in for findByIdForUpdate, say, or the
        // @Transactional boundary moved), two deposits racing on the same account could each read
        // the same stale balance and one update would silently vanish -- no exception, no error,
        // just a wrong final balance and a customer's money gone missing.
        String customerId = given().header("Authorization", "Bearer " + tellerToken)
                .contentType(ContentType.JSON)
                .body(Map.of(
                        "firstName", "Concurrency",
                        "lastName", "Check" + UUID.randomUUID().toString().substring(0, 8),
                        "email", "tc-concurrency-" + UUID.randomUUID() + "@example.com",
                        "dateOfBirth", "1990-01-01"))
                .post("/customers")
                .then().statusCode(201)
                .extract().path("id");

        given().header("Authorization", "Bearer " + adminToken)
                .contentType(ContentType.JSON)
                .body(Map.of("kycStatus", "VERIFIED"))
                .patch("/customers/{id}/kyc", customerId)
                .then().statusCode(200);

        String accountId = given().header("Authorization", "Bearer " + tellerToken)
                .contentType(ContentType.JSON)
                .body(Map.of("customerId", customerId, "accountType", "SAVINGS"))
                .post("/accounts")
                .then().statusCode(201)
                .extract().path("id");

        int concurrentDeposits = 15;
        BigDecimal amountEach = new BigDecimal("10.00");
        ExecutorService executor = Executors.newFixedThreadPool(concurrentDeposits);
        // Every thread counts down as soon as it's running, then blocks on the same gate, so the
        // main thread only releases them once all are genuinely poised to fire at the same
        // instant -- the thing that actually stresses a row lock, rather than N requests that
        // happen to land one after another closely in time.
        CountDownLatch ready = new CountDownLatch(concurrentDeposits);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<Integer>> futures = new ArrayList<>();
            for (int i = 0; i < concurrentDeposits; i++) {
                String idempotencyKey = "tc-concurrency-deposit-" + UUID.randomUUID();
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    start.await();
                    return given().header("Authorization", "Bearer " + tellerToken)
                            .header("Idempotency-Key", idempotencyKey)
                            .contentType(ContentType.JSON)
                            .body(Map.of("amount", amountEach))
                            .post("/accounts/{id}/deposits", accountId)
                            .statusCode();
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).as("every thread reached the gate").isTrue();
            start.countDown();
            for (Future<Integer> future : futures) {
                assertThat(future.get(30, TimeUnit.SECONDS)).isEqualTo(201);
            }
        } finally {
            executor.shutdown();
        }

        BigDecimal expectedBalance = amountEach.multiply(BigDecimal.valueOf(concurrentDeposits));
        given().header("Authorization", "Bearer " + tellerToken)
                .get("/accounts/{id}/balance", accountId)
                .then().statusCode(200)
                .body("balance", equalTo(expectedBalance.floatValue()));
    }

    @Test
    @Order(11)
    @DisplayName("simultaneous withdrawals and transfers cannot go past the daily debit limit together")
    void simultaneousDebitsDoNotOutrunTheDailyLimit() throws Exception {
        // The daily ceiling is 200,000 and one posting may be at most 100,000, so of three debits of
        // 90,000 the third must be refused. The limit sums what was debited today, and if it does so
        // before the account is locked, three requests that arrive together all read the same zero,
        // all pass, and then queue on the lock and all post -- 270,000 out in a day. Withdrawals and
        // transfers each check it separately, so each gets its own race.
        BigDecimal each = new BigDecimal("90000.00");

        String withdrawFrom = fundedAccount(new BigDecimal("300000.00"));
        List<Integer> withdrawals = race(3, i -> given().header("Authorization", "Bearer " + tellerToken)
                .header("Idempotency-Key", "tc-velocity-withdraw-" + UUID.randomUUID())
                .contentType(ContentType.JSON)
                .body(Map.of("amount", each))
                .post("/accounts/{id}/withdrawals", withdrawFrom)
                .statusCode());
        assertOneOfThreeRefused(withdrawals, withdrawFrom);

        String transferFrom = fundedAccount(new BigDecimal("300000.00"));
        String transferTo = fundedAccount(BigDecimal.ZERO);
        List<Integer> transfers = race(3, i -> given().header("Authorization", "Bearer " + tellerToken)
                .header("Idempotency-Key", "tc-velocity-transfer-" + UUID.randomUUID())
                .contentType(ContentType.JSON)
                .body(Map.of("sourceAccountId", transferFrom, "destinationAccountId", transferTo, "amount", each))
                .post("/transfers")
                .statusCode());
        assertOneOfThreeRefused(transfers, transferFrom);
    }

    @Test
    @Order(12)
    @DisplayName("missed accrual days are caught up from the ledger and status history on real Postgres")
    void missedAccrualDaysAreCaughtUpOnPostgres() {
        // MissedAccrualTest covers the rules on H2. This is the two queries behind them on the real
        // database: a type error in either would make every accrual after a gap fail, and the runner
        // logs and moves on, so those accounts would quietly stop earning at all.
        String accountId = fundedAccount(new BigDecimal("10000.00"));
        UUID id = UUID.fromString(accountId);
        jdbc.update("update ledger_entry set posted_at = ? where account_id = ?",
                java.sql.Timestamp.from(java.time.Instant.parse("2025-12-31T12:00:00Z")), id);
        interestService.accrue(id, java.time.LocalDate.of(2026, 1, 1));

        given().header("Authorization", "Bearer " + tellerToken)
                .contentType(ContentType.JSON).body(Map.of("reason", "Fraud report"))
                .post("/accounts/{id}/freeze", accountId)
                .then().statusCode(200);
        given().header("Authorization", "Bearer " + tellerToken)
                .contentType(ContentType.JSON).body(Map.of())
                .post("/accounts/{id}/unfreeze", accountId)
                .then().statusCode(200);
        // Frozen at midday on the 2nd, unfrozen at midday on the 4th: the 3rd and 4th opened frozen.
        jdbc.update("update account_status_change set changed_at = ? where account_id = ? and to_status = 'FROZEN'",
                java.sql.Timestamp.from(java.time.Instant.parse("2026-01-02T12:00:00Z")), id);
        jdbc.update("update account_status_change set changed_at = ? where account_id = ? and to_status = 'ACTIVE'",
                java.sql.Timestamp.from(java.time.Instant.parse("2026-01-04T12:00:00Z")), id);

        interestService.accrue(id, java.time.LocalDate.of(2026, 1, 6));

        // The 1st, 2nd, 5th and 6th at 0.9589 a day on 10,000.
        assertThat(accountRepository.findById(id).orElseThrow().getAccruedInterest())
                .isEqualByComparingTo("3.8356");
    }

    @Test
    @Order(13)
    @DisplayName("one interest tick reaches every account past the first batch on real Postgres")
    void oneInterestTickReachesEveryAccountOnPostgres() {
        // InterestRunnerBatchTest covers the loop on H2. What only Postgres can show is the keyset
        // itself: batches are taken in uuid order after the last id seen, starting from the all-zero
        // uuid, and an ordering that put any id below it would skip that account every day.
        List<UUID> ids = new ArrayList<>();
        UUID customerId = null;
        for (int i = 0; i < 205; i++) {
            if (i % 5 == 0) {
                customerId = customerService.create(new com.corebank.customer.dto.CreateCustomerRequest("Batch", "Holder",
                        "tc-batch-" + UUID.randomUUID() + "@example.com", null, java.time.LocalDate.of(1990, 1, 1))).id();
                customerService.updateKyc(customerId, com.corebank.customer.domain.KycStatus.VERIFIED, null,
                        com.corebank.config.TestDeciders.STAFF);
            }
            ids.add(accountService.open(new com.corebank.account.dto.OpenAccountRequest(customerId,
                    com.corebank.account.domain.AccountType.SAVINGS, "INR", BigDecimal.ZERO)).id());
        }

        new InterestRunner(interestService, new SimpleMeterRegistry()).run();

        java.time.LocalDate today = interestService.today();
        assertThat(accountRepository.findAllById(ids))
                .extracting(com.corebank.account.domain.Account::getInterestAccruedThrough)
                .hasSize(205)
                .containsOnly(today);
    }

    @Test
    @Order(14)
    @DisplayName("the payout back-fill records UTC's date on real Postgres, whatever the session's zone")
    void theCapitalisationBackFillIsUtcOnPostgres() {
        // V22 back-fills each account's last payout from its latest interest posting. The run reckons
        // days in UTC, so a payout late on the 1st in UTC -- already the 2nd in India -- must read as
        // the 1st, or the account would look paid in the wrong month. Run here with the session in
        // India on purpose: production databases are not always set to UTC.
        String accountId = fundedAccount(new BigDecimal("10000.00"));
        UUID id = UUID.fromString(accountId);
        interestService.accrue(id, java.time.LocalDate.of(2026, 9, 30));
        String reference = interestService.capitalise(id, java.time.LocalDate.of(2026, 10, 1)).orElseThrow();
        jdbc.update("update bank_transaction set posted_at = ? where reference = ?",
                java.sql.Timestamp.from(java.time.Instant.parse("2026-10-01T22:00:00Z")), reference);
        jdbc.update("update account set interest_capitalised_on = null where id = ?", id);

        com.corebank.config.MigrationSql.runFor(jdbc,
                com.corebank.config.MigrationSql.statement(
                        "V22__interest_capitalised_on.sql", "UPDATE account"),
                "Asia/Kolkata", id);

        assertThat(accountRepository.findById(id).orElseThrow().getInterestCapitalisedOn())
                .isEqualTo(java.time.LocalDate.of(2026, 10, 1));
    }

    @Test
    @Order(15)
    @DisplayName("a customer is suspended, reinstated and closed with real tokens on real Postgres")
    void customerLifecycleOnPostgres() {
        // CustomerLifecycleTest covers the rules on H2 with mocked tokens. This is V23's table, its
        // identity column and its constraints on the real database, the row lock opening an account
        // now takes, and the roles and the recorded name coming from a token Keycloak really issued.
        String accountId = fundedAccount(new BigDecimal("500.00"));
        String customerId = given().header("Authorization", "Bearer " + tellerToken)
                .get("/accounts/{id}", accountId)
                .then().statusCode(200).extract().path("customerId");

        given().header("Authorization", "Bearer " + tellerToken)
                .contentType(ContentType.JSON).body(Map.of("reason", "Fraud report"))
                .post("/customers/{id}/suspend", customerId)
                .then().statusCode(403);
        given().header("Authorization", "Bearer " + adminToken)
                .contentType(ContentType.JSON).body(Map.of("reason", "Fraud report"))
                .post("/customers/{id}/suspend", customerId)
                .then().statusCode(200).body("status", equalTo("SUSPENDED"));

        given().header("Authorization", "Bearer " + tellerToken)
                .header("Idempotency-Key", "tc-lifecycle-refused-" + UUID.randomUUID())
                .contentType(ContentType.JSON).body(Map.of("amount", new BigDecimal("100.00")))
                .post("/accounts/{id}/withdrawals", accountId)
                .then().statusCode(422).body("code", equalTo("CUSTOMER_NOT_ACTIVE"));
        given().header("Authorization", "Bearer " + tellerToken)
                .contentType(ContentType.JSON).body(Map.of("customerId", customerId, "accountType", "SAVINGS"))
                .post("/accounts")
                .then().statusCode(422).body("code", equalTo("CUSTOMER_NOT_ELIGIBLE"));

        given().header("Authorization", "Bearer " + adminToken)
                .contentType(ContentType.JSON).body(Map.of())
                .post("/customers/{id}/reinstate", customerId)
                .then().statusCode(200).body("status", equalTo("ACTIVE"));
        given().header("Authorization", "Bearer " + adminToken)
                .contentType(ContentType.JSON).body(Map.of("reason", "Left the bank"))
                .post("/customers/{id}/close", customerId)
                .then().statusCode(422).body("code", equalTo("CLOSURE_BLOCKED"));

        given().header("Authorization", "Bearer " + tellerToken)
                .header("Idempotency-Key", "tc-lifecycle-empty-" + UUID.randomUUID())
                .contentType(ContentType.JSON).body(Map.of("amount", new BigDecimal("500.00")))
                .post("/accounts/{id}/withdrawals", accountId)
                .then().statusCode(201);
        given().header("Authorization", "Bearer " + adminToken)
                .contentType(ContentType.JSON).body(Map.of("reason", "Customer request"))
                .post("/accounts/{id}/close", accountId)
                .then().statusCode(200);
        given().header("Authorization", "Bearer " + adminToken)
                .contentType(ContentType.JSON).body(Map.of("reason", "Left the bank"))
                .post("/customers/{id}/close", customerId)
                .then().statusCode(200).body("status", equalTo("CLOSED"));

        var history = given().header("Authorization", "Bearer " + tellerToken)
                .get("/customers/{id}/status-changes", customerId)
                .then().statusCode(200).extract();
        assertThat(history.<List<String>>path("content.toStatus")).containsExactly("CLOSED", "ACTIVE", "SUSPENDED");
        assertThat(history.<List<String>>path("content.reason")).containsExactly("Left the bank", null, "Fraud report");
        assertThat(history.<List<String>>path("content.changedByName")).doesNotContainNull();
    }

    @Test
    @Order(16)
    @DisplayName("a posting made while OpenSearch is down becomes searchable once it is back")
    void searchCatchesUpAfterAnOpenSearchOutage() {
        // Each index attempt against a paused OpenSearch times out after the 5-second socket
        // timeout, the way an unreachable one would. The indexer used to log that and drop the
        // batch, so this deposit would never have been searchable.
        String accountId = fundedAccount(new BigDecimal("100.00"));
        // One word: search matches any shared word, and "tc-...-marker" would also find Order(4)'s.
        String marker = "outage" + UUID.randomUUID().toString().replace("-", "");
        double retriesBefore = searchRetries();

        var docker = OPENSEARCH.getDockerClient();
        docker.pauseContainerCmd(OPENSEARCH.getContainerId()).exec();
        try {
            given().header("Authorization", "Bearer " + tellerToken)
                    .header("Idempotency-Key", "tc-outage-" + UUID.randomUUID())
                    .contentType(ContentType.JSON)
                    .body(Map.of("amount", 25.00, "description", marker))
                    .post("/accounts/{id}/deposits", accountId)
                    .then().statusCode(201);

            // Failed and come back for more at least twice: long past where the old code gave up.
            await().atMost(Duration.ofSeconds(60)).until(() -> searchRetries() >= retriesBefore + 2);
        } finally {
            docker.unpauseContainerCmd(OPENSEARCH.getContainerId()).exec();
        }

        await().atMost(Duration.ofSeconds(120)).untilAsserted(() ->
                given().header("Authorization", "Bearer " + tellerToken)
                        .queryParam("q", marker)
                        .get("/search/transactions")
                        .then().statusCode(200)
                        .body("totalHits", equalTo(1))
                        .body("hits[0].description", equalTo(marker)));
    }

    /** Failed attempts the transaction indexer will retry; -1 before the counter exists. */
    private double searchRetries() {
        Counter retries = meterRegistry.find("corebank.search.index.retries").tag("kind", "transaction").counter();
        return retries == null ? -1 : retries.count();
    }

    @Test
    @Order(17)
    @DisplayName("the ledger check runs on real Postgres, finds this suite's books clean, and finds a drifted balance")
    void theLedgerCheckWorksOnPostgres() {
        // Last on purpose: by now this suite has posted real deposits, withdrawals, racing transfers
        // and interest through the real database, and the books must still add up. LedgerCheckTest
        // proves each rule on H2; what only this can show is that the SQL runs on PostgreSQL --
        // direction against normal_balance, its uuid and numeric grouping -- and agrees with it.
        var clean = given().header("Authorization", "Bearer " + adminToken)
                .get("/admin/ledger-check")
                .then().statusCode(200).extract();
        assertThat(clean.<List<?>>path("checks")).hasSize(5);
        assertThat(clean.<List<List<?>>>path("checks.discrepancies")).allSatisfy(found -> assertThat(found).isEmpty());
        assertThat(clean.<Boolean>path("clean")).isTrue();

        given().header("Authorization", "Bearer " + tellerToken)
                .get("/admin/ledger-check")
                .then().statusCode(403);

        String accountId = fundedAccount(new BigDecimal("100.00"));
        UUID id = UUID.fromString(accountId);
        jdbc.update("update account set balance = balance + 5 where id = ?", id);
        try {
            given().header("Authorization", "Bearer " + adminToken)
                    .get("/admin/ledger-check")
                    .then().statusCode(200)
                    .body("clean", equalTo(false))
                    .body("checks[1].check", equalTo("BALANCE_MATCHES_LEDGER"))
                    .body("checks[1].discrepancies.size()", equalTo(1));
        } finally {
            jdbc.update("update account set balance = balance - 5 where id = ?", id);
        }
    }

    private void assertOneOfThreeRefused(List<Integer> statuses, String accountId) {
        assertThat(statuses).as("two debits fit under the daily limit and the third does not")
                .containsExactlyInAnyOrder(201, 201, 422);
        given().header("Authorization", "Bearer " + tellerToken)
                .get("/accounts/{id}/balance", accountId)
                .then().statusCode(200)
                .body("balance", equalTo(new BigDecimal("120000.00").floatValue()));
    }

    /** A verified customer's new savings account, with {@code balance} deposited into it. */
    private String fundedAccount(BigDecimal balance) {
        String customerId = given().header("Authorization", "Bearer " + tellerToken)
                .contentType(ContentType.JSON)
                .body(Map.of("firstName", "Velocity", "lastName", "Check",
                        "email", "tc-velocity-" + UUID.randomUUID() + "@example.com", "dateOfBirth", "1990-01-01"))
                .post("/customers")
                .then().statusCode(201).extract().path("id");
        given().header("Authorization", "Bearer " + adminToken)
                .contentType(ContentType.JSON).body(Map.of("kycStatus", "VERIFIED"))
                .patch("/customers/{id}/kyc", customerId)
                .then().statusCode(200);
        String accountId = given().header("Authorization", "Bearer " + tellerToken)
                .contentType(ContentType.JSON).body(Map.of("customerId", customerId, "accountType", "SAVINGS"))
                .post("/accounts")
                .then().statusCode(201).extract().path("id");
        if (balance.signum() > 0) {
            given().header("Authorization", "Bearer " + tellerToken)
                    .header("Idempotency-Key", "tc-velocity-fund-" + UUID.randomUUID())
                    .contentType(ContentType.JSON).body(Map.of("amount", balance))
                    .post("/accounts/{id}/deposits", accountId)
                    .then().statusCode(201);
        }
        return accountId;
    }

    /**
     * Runs {@code n} requests released through one gate, as concurrentDepositsDoNotLoseAnUpdate does,
     * and returns their status codes.
     */
    private static List<Integer> race(int n, java.util.function.IntFunction<Integer> request) throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(n);
        CountDownLatch ready = new CountDownLatch(n);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<Integer>> futures = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                int index = i;
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    start.await();
                    return request.apply(index);
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).as("every thread reached the gate").isTrue();
            start.countDown();
            List<Integer> statuses = new ArrayList<>();
            for (Future<Integer> future : futures) {
                statuses.add(future.get(30, TimeUnit.SECONDS));
            }
            return statuses;
        } finally {
            executor.shutdown();
        }
    }

    @Test
    @Order(10)
    @DisplayName("a deposit reaches its owner as a notification over real Kafka, and a replay of it does not")
    void notificationsArriveOverRealKafkaAndReplaysDoNot() {
        // Everything NotificationServiceTest cannot reach: the real listener, its consumer group and
        // deserializer, and the replayed flag surviving a real broker rather than an in-memory row.
        String customerId = given().header("Authorization", "Bearer " + tellerToken)
                .contentType(ContentType.JSON)
                .body(Map.of("firstName", "Notify", "lastName", "Verification",
                        "email", "tc-notify-" + UUID.randomUUID() + "@example.com", "dateOfBirth", "1990-01-01"))
                .post("/customers")
                .then().statusCode(201).extract().path("id");
        given().header("Authorization", "Bearer " + adminToken)
                .contentType(ContentType.JSON).body(Map.of("kycStatus", "VERIFIED"))
                .patch("/customers/{id}/kyc", customerId)
                .then().statusCode(200);
        var account = given().header("Authorization", "Bearer " + tellerToken)
                .contentType(ContentType.JSON).body(Map.of("customerId", customerId, "accountType", "SAVINGS"))
                .post("/accounts")
                .then().statusCode(201).extract();
        String accountId = account.path("id");
        String accountNumber = account.path("accountNumber");
        String masked = "XXXX" + accountNumber.substring(accountNumber.length() - 4);

        var deposit = given().header("Authorization", "Bearer " + adminToken)
                .header("Idempotency-Key", "tc-notify-deposit-" + UUID.randomUUID())
                .contentType(ContentType.JSON).body(Map.of("amount", 500.00, "description", "Notify"))
                .post("/accounts/{id}/deposits", accountId)
                .then().statusCode(201).extract();
        String reference = deposit.path("reference");
        java.time.Instant postedAt = java.time.Instant.parse(deposit.path("postedAt"));

        await().atMost(Duration.ofSeconds(15)).untilAsserted(() ->
                given().header("Authorization", "Bearer " + tellerToken)
                        .get("/customers/{id}/notifications", customerId)
                        .then().statusCode(200)
                        .body("totalElements", equalTo(1))
                        .body("content[0].message", equalTo("500.00 INR credited to account " + masked)));

        // Forget it was ever announced -- the position of every posting from before notifications
        // existed, and of interest before it published at all. Without this the replayed copy would
        // hit the dedupe key and be a no-op whether or not replays are skipped, proving nothing.
        notificationRepository.deleteAll(notificationRepository.findAll().stream()
                .filter(notification -> reference.equals(notification.getTransactionReference()))
                .toList());

        // Replay the deposit, then reverse it. Both are keyed by the deposit's reference, so they
        // share its partition and are consumed in this order: once the reversal is announced, the
        // replayed copy has been read too -- and absence is proven by ordering, not by waiting.
        given().header("Authorization", "Bearer " + adminToken)
                .queryParam("since", postedAt.minusSeconds(1).toString())
                .queryParam("until", postedAt.plusSeconds(1).toString())
                .post("/admin/outbox/replay/transactions")
                .then().statusCode(200);
        given().header("Authorization", "Bearer " + adminToken)
                .header("Idempotency-Key", "tc-notify-reversal-" + UUID.randomUUID())
                .contentType(ContentType.JSON).body(Map.of("reason", "Testcontainers reversal"))
                .post("/transactions/{reference}/reversal", reference)
                .then().statusCode(201);

        await().atMost(Duration.ofSeconds(15)).untilAsserted(() ->
                given().header("Authorization", "Bearer " + tellerToken)
                        .get("/customers/{id}/notifications", customerId)
                        .then().statusCode(200)
                        .body("content[0].message",
                                equalTo("A credit of 500.00 INR to account " + masked + " was reversed")));

        given().header("Authorization", "Bearer " + tellerToken)
                .get("/customers/{id}/notifications", customerId)
                .then().statusCode(200)
                .body("totalElements", equalTo(1));
    }

    private static ClientInterceptor bearer(String token) {
        Metadata metadata = new Metadata();
        metadata.put(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER), "Bearer " + token);
        return MetadataUtils.newAttachHeadersInterceptor(metadata);
    }

    @Test
    @Order(18)
    @DisplayName("a malformed message on either topic is skipped, and everything behind it still arrives")
    void malformedMessagesDoNotStopTheConsumers() throws Exception {
        // One message that is not valid JSON for its type, on every partition of both topics, so
        // whatever comes next is behind one. Before ErrorHandlingDeserializer this stopped every
        // consumer of the topic for good: the client threw on poll, before any listener or error
        // handler saw a record, and polled the same offset again in a tight loop.
        double malformedBefore = backgroundFailures("malformed-events");
        try (var producer = new org.apache.kafka.clients.producer.KafkaProducer<String, String>(Map.<String, Object>of(
                org.apache.kafka.clients.producer.ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers(),
                org.apache.kafka.clients.producer.ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG,
                "org.apache.kafka.common.serialization.StringSerializer",
                org.apache.kafka.clients.producer.ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG,
                "org.apache.kafka.common.serialization.StringSerializer"))) {
            for (String topic : List.of(com.corebank.transaction.messaging.TransactionEventPublisher.TOPIC,
                    com.corebank.customer.messaging.CustomerEventPublisher.TOPIC)) {
                for (int partition = 0; partition < com.corebank.config.KafkaTopicConfig.PARTITIONS; partition++) {
                    producer.send(new org.apache.kafka.clients.producer.ProducerRecord<>(topic, partition, "malformed", "not json {")).get();
                }
            }
        }

        String accountId = fundedAccount(new BigDecimal("100.00"));
        String marker = "malformed" + UUID.randomUUID().toString().replace("-", "");
        String reference = given().header("Authorization", "Bearer " + tellerToken)
                .header("Idempotency-Key", "tc-malformed-" + UUID.randomUUID())
                .contentType(ContentType.JSON)
                .body(Map.of("amount", 10.00, "description", marker))
                .post("/accounts/{id}/deposits", accountId)
                .then().statusCode(201)
                .extract().path("reference");

        // Notifications, a record listener.
        await().atMost(Duration.ofSeconds(60)).until(() -> jdbc.queryForObject(
                "select count(*) from notification where transaction_reference = ?", Long.class, reference) > 0);
        // Search, a batch listener on each topic: the deposit, and the customer fundedAccount created.
        await().atMost(Duration.ofSeconds(60)).untilAsserted(() ->
                given().header("Authorization", "Bearer " + tellerToken)
                        .queryParam("q", marker)
                        .get("/search/transactions")
                        .then().statusCode(200)
                        .body("totalHits", equalTo(1)));
        String customerNumber = jdbc.queryForObject(
                "select c.customer_number from customer c join account a on a.customer_id = c.id where a.id = ?",
                String.class, UUID.fromString(accountId));
        await().atMost(Duration.ofSeconds(60)).untilAsserted(() ->
                given().header("Authorization", "Bearer " + tellerToken)
                        .queryParam("q", customerNumber)
                        .get("/search/customers")
                        .then().statusCode(200)
                        .body("hits.customerNumber", org.hamcrest.Matchers.hasItem(customerNumber)));

        // Skipped and counted: three partitions of each topic, by notifications and the two indexers.
        assertThat(backgroundFailures("malformed-events") - malformedBefore).isEqualTo(9);
    }

    private double backgroundFailures(String task) {
        Counter counter = meterRegistry.find("corebank.background.failures").tag("task", task).counter();
        return counter == null ? 0 : counter.count();
    }

    @Test
    @Order(19)
    @DisplayName("an abandoned idempotency claim is taken over on Postgres, and one from before claim tokens is not")
    void abandonedIdempotencyClaimsOnPostgres() {
        // What a crash between claiming a key and completing it leaves. The body is sent as written
        // here, so the planted claim's request hash matches what the controller computes from it.
        String accountId = fundedAccount(new BigDecimal("100.00"));
        String body = "{\"amount\":30.00,\"description\":\"abandoned claim\"}";
        String hash = idempotencyService.requestHash(new com.corebank.transaction.dto.AmountRequest(
                new BigDecimal("30.00"), null, "abandoned claim"));
        String abandonedKey = "tc-abandoned-" + UUID.randomUUID();
        String legacyKey = "tc-legacy-" + UUID.randomUUID();
        String insert = """
                insert into idempotency_record (id, scope, idempotency_key, request_hash, status, created_at, claim_token)
                values (?, ?, ?, ?, 'IN_PROGRESS', ?, ?)
                """;
        jdbc.update(insert, UUID.randomUUID(), "deposit:" + accountId, abandonedKey, hash,
                java.sql.Timestamp.from(java.time.Instant.now().minusSeconds(300)), UUID.randomUUID());
        jdbc.update(insert, UUID.randomUUID(), "deposit:" + accountId, legacyKey, hash,
                java.sql.Timestamp.from(java.time.Instant.now().minusSeconds(86_400)), null);

        for (String replayed : List.of("false", "true")) {
            given().header("Authorization", "Bearer " + tellerToken)
                    .header("Idempotency-Key", abandonedKey)
                    .contentType(ContentType.JSON)
                    .body(body)
                    .post("/accounts/{id}/deposits", accountId)
                    .then().statusCode(201)
                    .header("Idempotency-Replayed", replayed);
        }
        given().header("Authorization", "Bearer " + tellerToken)
                .get("/accounts/{id}", accountId)
                .then().statusCode(200).body("balance", equalTo(130.00f));

        // From before claims carried a token: it may have posted, so it is never taken over.
        given().header("Authorization", "Bearer " + tellerToken)
                .header("Idempotency-Key", legacyKey)
                .contentType(ContentType.JSON)
                .body(body)
                .post("/accounts/{id}/deposits", accountId)
                .then().statusCode(409)
                .body("code", equalTo("REQUEST_IN_PROGRESS"));
        given().header("Authorization", "Bearer " + tellerToken)
                .get("/accounts/{id}", accountId)
                .then().statusCode(200).body("balance", equalTo(130.00f));
    }

    @Test
    @Order(20)
    @DisplayName("retention deletes old published events and expired keys on Postgres, and nothing still needed")
    void retentionOnPostgres() {
        // The batched DELETE ... WHERE id IN (SELECT ... LIMIT ?) is the part H2 cannot vouch for.
        java.util.function.Function<Long, java.sql.Timestamp> daysAgo = days ->
                java.sql.Timestamp.from(java.time.Instant.now().minus(java.time.Duration.ofDays(days)));
        String outbox = """
                insert into outbox_event (id, aggregate_type, topic, event_key, payload, created_at, published_at)
                values (?, 'TRANSACTION', 'corebank.transactions.posted', 'tc-retention', '{}', ?, ?)
                """;
        UUID oldPublished = UUID.randomUUID();
        UUID oldUnpublished = UUID.randomUUID();
        jdbc.update(outbox, oldPublished, daysAgo.apply(9L), daysAgo.apply(8L));
        jdbc.update(outbox, oldUnpublished, daysAgo.apply(30L), null);
        String key = """
                insert into idempotency_record (id, scope, idempotency_key, request_hash, status, created_at, completed_at, claim_token)
                values (?, 'tc-retention', ?, 'hash', ?, ?, ?, ?)
                """;
        UUID expired = UUID.randomUUID();
        UUID current = UUID.randomUUID();
        jdbc.update(key, expired, "tc-expired-" + expired, "COMPLETED", daysAgo.apply(11L), daysAgo.apply(11L), UUID.randomUUID());
        jdbc.update(key, current, "tc-current-" + current, "COMPLETED", daysAgo.apply(9L), daysAgo.apply(9L), UUID.randomUUID());

        com.corebank.retention.RetentionService.Pruned pruned = retentionService.prune();

        java.util.function.BiFunction<String, UUID, Long> count = (table, id) ->
                jdbc.queryForObject("select count(*) from " + table + " where id = ?", Long.class, id);
        assertThat(count.apply("outbox_event", oldPublished)).isZero();
        assertThat(count.apply("outbox_event", oldUnpublished)).isEqualTo(1);
        assertThat(count.apply("idempotency_record", expired)).isZero();
        assertThat(count.apply("idempotency_record", current)).isEqualTo(1);
        assertThat(pruned.outboxEvents()).isPositive();
        assertThat(pruned.idempotencyRecords()).isPositive();
        jdbc.update("delete from outbox_event where id = ?", oldUnpublished);
    }

    /**
     * Runs {@code change} in a transaction, and while it is still open -- after it has evicted the
     * account's cached detail, before it commits -- reads the account from another thread, the way a
     * second browser tab or a gRPC poller would. That read sees the committed, old state.
     */
    private void changeWhileAnotherReaderCaches(UUID accountId, Runnable change) throws Exception {
        var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            new org.springframework.transaction.support.TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                com.corebank.common.security.Actors.runAs(
                        com.corebank.common.security.Actor.system("cache-race-test"), change);
                try {
                    executor.submit(() -> accountService.get(accountId)).get(30, java.util.concurrent.TimeUnit.SECONDS);
                } catch (Exception ex) {
                    throw new IllegalStateException(ex);
                }
            });
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    @Order(21)
    @DisplayName("a balance read while a deposit commits is not cached past the commit, on real Redis")
    void aDepositIsNotHiddenByAReadDuringItsTransaction() throws Exception {
        // The cache used to be evicted inside the posting's transaction, before it committed. A read in
        // between missed the cache, read the old balance, and cached it for the 30-second TTL, with
        // nothing to evict it again once the deposit committed.
        UUID accountId = UUID.fromString(fundedAccount(new BigDecimal("100.00")));
        assertThat(accountService.get(accountId).balance()).isEqualByComparingTo("100.00");

        changeWhileAnotherReaderCaches(accountId, () -> transactionService.deposit(accountId,
                new com.corebank.transaction.dto.AmountRequest(new BigDecimal("5.00"), "INR", "Cache race"),
                "tc-cache-race-" + UUID.randomUUID()));

        assertThat(accountService.get(accountId).balance()).isEqualByComparingTo("105.00");
        given().header("Authorization", "Bearer " + tellerToken)
                .get("/accounts/{id}", accountId)
                .then().statusCode(200).body("balance", equalTo(105.00f));
    }

    @Test
    @Order(22)
    @DisplayName("a status read while a freeze commits is not cached past the commit, on real Redis")
    void aFreezeIsNotHiddenByAReadDuringItsTransaction() throws Exception {
        UUID accountId = UUID.fromString(fundedAccount(new BigDecimal("100.00")));
        assertThat(accountService.get(accountId).status()).isEqualTo(com.corebank.account.domain.AccountStatus.ACTIVE);

        changeWhileAnotherReaderCaches(accountId, () -> accountService.changeStatus(
                accountId, com.corebank.account.domain.AccountStatus.FROZEN, "Cache race test"));

        assertThat(accountService.get(accountId).status()).isEqualTo(com.corebank.account.domain.AccountStatus.FROZEN);
    }

    @Test
    @Order(23)
    @DisplayName("on Postgres, a deposit does not wait for another deposit's open transaction on the cash account")
    void depositsDoNotQueueOnTheCashAccountOnPostgres() throws Exception {
        // Every deposit posts a leg against the one rupee cash account, which used to be locked until
        // commit: at 60 load-test users, 87% of the lock waits in money movement were on that row.
        UUID first = UUID.fromString(fundedAccount(new BigDecimal("100.00")));
        UUID second = UUID.fromString(fundedAccount(new BigDecimal("100.00")));
        var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        com.corebank.common.security.Actor teller = com.corebank.common.security.Actor.system("hot-row-test");
        try {
            new org.springframework.transaction.support.TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                com.corebank.common.security.Actors.runAs(teller, () -> transactionService.deposit(first,
                        new com.corebank.transaction.dto.AmountRequest(new BigDecimal("10.00"), "INR", "Hot row"),
                        "tc-hot-row-" + UUID.randomUUID()));
                try {
                    executor.submit(() -> com.corebank.common.security.Actors.runAs(teller, () -> transactionService.deposit(second,
                            new com.corebank.transaction.dto.AmountRequest(new BigDecimal("20.00"), "INR", "Hot row"),
                            "tc-hot-row-" + UUID.randomUUID()))).get(10, java.util.concurrent.TimeUnit.SECONDS);
                } catch (Exception ex) {
                    throw new AssertionError("the second deposit waited for the first one's transaction", ex);
                }
            });
        } finally {
            executor.shutdownNow();
        }
        assertThat(accountService.get(first).balance()).isEqualByComparingTo("110.00");
        assertThat(accountService.get(second).balance()).isEqualByComparingTo("120.00");

        // And the books still add up: debits equal credits, every customer balance equals its entries.
        given().header("Authorization", "Bearer " + adminToken)
                .get("/admin/ledger-check")
                .then().statusCode(200)
                .body("clean", equalTo(true));
    }
}
