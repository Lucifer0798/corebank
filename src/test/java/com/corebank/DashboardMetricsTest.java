package com.corebank;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.corebank.account.domain.AccountType;
import com.corebank.account.dto.OpenAccountRequest;
import com.corebank.account.service.AccountService;
import com.corebank.common.security.Actors;
import com.corebank.config.TestActorListener;
import com.corebank.config.TestDeciders;
import com.corebank.customer.domain.KycStatus;
import com.corebank.customer.dto.CreateCustomerRequest;
import com.corebank.customer.service.CustomerService;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.micrometer.metrics.test.autoconfigure.AutoConfigureMetrics;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.MediaType;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.yaml.snakeyaml.Yaml;

/**
 * Every Grafana panel asks for something the application really exports.
 *
 * <p>A panel whose query matches nothing is simply empty, which looks the same as a quiet system.
 * The p95 latency panel was like that from the day it was added: it reads the request timer's
 * buckets, and Spring Boot exports none unless told to. AlertRulesTest does this job for the alert
 * rules; this does it for the dashboard, against a real scrape of the running application.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@AutoConfigureMetrics // Boot exports no metrics from a test unless asked.
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DashboardMetricsTest {

    private static final Path DASHBOARDS = Path.of("observability", "grafana", "dashboards");
    private static final Pattern SELECTOR = Pattern.compile("([a-zA-Z_:][a-zA-Z0-9_:]*)\\{([^}]*)}");
    private static final Pattern EQUALS = Pattern.compile("([a-zA-Z_]+)\\s*=\\s*\"([^\"]*)\"");
    private static final Pattern GROUPING = Pattern.compile("\\bby\\s*\\(([^)]*)\\)");
    private static final Pattern LEGEND = Pattern.compile("\\{\\{\\s*([a-zA-Z_]+)\\s*}}");

    @LocalServerPort
    private int port;

    @Autowired
    private CustomerService customerService;

    @Autowired
    private AccountService accountService;

    @Autowired
    private MockMvc mockMvc;

    private List<String> scraped;

    /**
     * The tests' application.yml replaces the real one, so what the real one says about metrics
     * has to be brought in here. Without this the test would pass or fail on Boot's defaults.
     */
    @DynamicPropertySource
    static void theRealMetricSettings(DynamicPropertyRegistry registry) throws IOException {
        Path real = Path.of("src", "main", "resources", "application.yml");
        for (PropertySource<?> source : new YamlPropertySourceLoader().load("main", new FileSystemResource(real))) {
            for (String name : ((EnumerablePropertySource<?>) source).getPropertyNames()) {
                if (name.startsWith("management.metrics.") || name.startsWith("management.endpoints.")
                        || name.equals("spring.application.name")) {
                    registry.add(name, () -> source.getProperty(name));
                }
            }
        }
    }

    @BeforeAll
    void useTheApplicationThenScrapeIt() throws Exception {
        AtomicReference<UUID> account = new AtomicReference<>();
        Actors.runAs(TestActorListener.STAFF, () -> account.set(anOpenAccount()));
        // The same deposit twice with one key: a posting, then a replay of it.
        for (int i = 0; i < 2; i++) {
            mockMvc.perform(post("/api/v1/accounts/{id}/deposits", account.get())
                            .with(jwt().authorities(new SimpleGrantedAuthority("ROLE_TELLER")))
                            .header("Idempotency-Key", "dashboard-metrics")
                            .contentType(MediaType.APPLICATION_JSON).content("{\"amount\":100.00}"))
                    .andExpect(status().is2xxSuccessful());
        }
        get("/actuator/health/liveness");

        HttpResponse<String> scrape = get("/actuator/prometheus");
        assertThat(scrape.statusCode()).isEqualTo(200);
        scraped = scrape.body().lines().filter(line -> !line.startsWith("#")).toList();
    }

    private UUID anOpenAccount() {
        UUID customer = customerService.create(new CreateCustomerRequest("Dash", "Board",
                "dash.board@example.com", null, LocalDate.of(1990, 1, 1))).id();
        customerService.updateKyc(customer, KycStatus.VERIFIED, "Test fixture", TestDeciders.STAFF);
        return accountService.open(
                new OpenAccountRequest(customer, AccountType.SAVINGS, "INR", BigDecimal.ZERO)).id();
    }

    private HttpResponse<String> get(String path) throws Exception {
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).build(),
                    HttpResponse.BodyHandlers.ofString());
        }
    }

    private record Query(String panel, String expr, String legend) {
    }

    @SuppressWarnings("unchecked")
    private static List<Query> queries() throws IOException {
        List<Query> queries = new ArrayList<>();
        try (var files = Files.newDirectoryStream(DASHBOARDS, "*.json")) {
            for (Path file : files) {
                // JSON is YAML, near enough for a dashboard.
                Map<String, Object> dashboard = new Yaml().load(Files.readString(file));
                for (Map<String, Object> panel : (List<Map<String, Object>>) dashboard.get("panels")) {
                    for (Map<String, Object> target
                            : (List<Map<String, Object>>) panel.getOrDefault("targets", List.of())) {
                        queries.add(new Query((String) panel.get("title"), (String) target.get("expr"),
                                (String) target.getOrDefault("legendFormat", "")));
                    }
                }
            }
        }
        return queries;
    }

    @Test
    @DisplayName("every panel's query matches a series the application exports, with the labels it groups by")
    void everyPanelHasSomethingToShow() throws IOException {
        List<Query> queries = queries();
        assertThat(queries).as("the dashboards' queries").isNotEmpty();

        assertThat(queries).allSatisfy(query -> {
            Set<String> labels = new TreeSet<>();
            GROUPING.matcher(query.expr()).results()
                    .forEach(by -> labels.addAll(List.of(by.group(1).trim().split("\\s*,\\s*"))));
            LEGEND.matcher(query.legend()).results().forEach(legend -> labels.add(legend.group(1)));

            Matcher selector = SELECTOR.matcher(query.expr());
            int selectors = 0;
            while (selector.find()) {
                selectors++;
                String metric = selector.group(1);
                List<String> wanted = new ArrayList<>();
                labels.forEach(label -> wanted.add(label + "=\""));
                Matcher equals = EQUALS.matcher(selector.group(2));
                while (equals.find()) {
                    // job and instance are Prometheus's own, added on scraping.
                    if (!Set.of("job", "instance").contains(equals.group(1))) {
                        wanted.add(equals.group(1) + "=\"" + equals.group(2) + "\"");
                    }
                }
                assertThat(scraped).as("'%s' reads %s with %s", query.panel(), metric, wanted)
                        .anyMatch(line -> line.startsWith(metric + "{") && wanted.stream().allMatch(line::contains));
            }
            assertThat(selectors).as("series '%s' reads", query.panel()).isPositive();
        });
    }

    @Test
    @DisplayName("request times are bucketed finely enough to tell a fast request from a slow one")
    void requestTimesAreBucketed() {
        // histogram_quantile can only answer to the nearest bucket, and answers with the largest
        // finite one for anything slower.
        Set<Double> limits = new TreeSet<>();
        Pattern bucket = Pattern.compile("^http_server_requests_seconds_bucket\\{.*\\ble=\"([0-9.eE-]+)\"");
        scraped.forEach(line -> bucket.matcher(line).results()
                .forEach(match -> limits.add(Double.valueOf(match.group(1)))));

        assertThat(limits).contains(0.01, 0.1, 1.0, 10.0);
        // Every endpoint, status and outcome carries the whole set, so it has to stay short.
        assertThat(limits).hasSizeLessThanOrEqualTo(15);
    }
}
