package com.corebank.testcontainers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import org.yaml.snakeyaml.Yaml;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * An alert sent to Alertmanager arrives as an email, through the real config and start script.
 *
 * <p>test-alertmanager.sh proves the config loads and routes each rule; this proves a mail server
 * receives the result. Mailpit stands in for it, here as in compose, and asks for a login, so the
 * password has to make it from the environment through the start script's password file. The
 * password holds characters that would break the YAML or the script's sed if they were pasted in.
 *
 * <p>Both images come from compose.yaml, so this tests what compose runs. The one change from the
 * real config is the grouping waits, cut from 30 seconds and 2 minutes to 1 second: they decide when
 * a mail goes, not whether.
 */
@Testcontainers
class AlertDeliveryIT {

    private static final String USERNAME = "corebank-alerts";
    // Every character here would break the YAML or the start script's sed if pasted in. No spaces:
    // Mailpit cannot take a password with one.
    private static final String PASSWORD = "p@ss'w|rd&{{x}}\"#:";
    private static final List<String> RECIPIENTS = List.of("oncall@corebank.test", "ledger@corebank.test");

    private static final Network NETWORK = Network.newNetwork();

    @Container
    static final GenericContainer<?> MAILPIT = new GenericContainer<>(image("mailpit"))
            .withNetwork(NETWORK)
            .withNetworkAliases("mailpit")
            .withEnv("MP_SMTP_AUTH", USERNAME + ":" + PASSWORD)
            // Mailpit, like a real server, otherwise refuses a login over a connection without TLS.
            .withEnv("MP_SMTP_AUTH_ALLOW_INSECURE", "true")
            .withExposedPorts(8025)
            .waitingFor(Wait.forHttp("/readyz").forPort(8025));

    @Container
    static final GenericContainer<?> ALERTMANAGER = new GenericContainer<>(image("alertmanager"))
            .dependsOn(MAILPIT)
            .withNetwork(NETWORK)
            .withCopyToContainer(Transferable.of(read("observability/alertmanager-start.sh")),
                    "/etc/alertmanager/alertmanager-start.sh")
            .withCopyToContainer(Transferable.of(withShortWaits(read("observability/alertmanager.yml"))),
                    "/etc/alertmanager/alertmanager.yml")
            .withCreateContainerCmdModifier(cmd -> cmd.withEntrypoint("sh"))
            .withCommand("/etc/alertmanager/alertmanager-start.sh", "--storage.path=/alertmanager")
            // No ALERT_SMTP_HOST: the default, Mailpit without TLS, is what compose and kind use.
            .withEnv("ALERT_EMAIL_TO", String.join(",", RECIPIENTS))
            .withEnv("ALERT_SMTP_USERNAME", USERNAME)
            .withEnv("ALERT_SMTP_PASSWORD", PASSWORD)
            .withExposedPorts(9093)
            .waitingFor(Wait.forHttp("/-/ready").forPort(9093));

    private final HttpClient http = HttpClient.newHttpClient();
    private final ObjectMapper json = new ObjectMapper();

    @Test
    @DisplayName("a critical alert is mailed to everyone listed, marked critical, and mailed again when it clears")
    void aCriticalAlertIsMailedAndItsResolutionToo() throws Exception {
        Instant started = Instant.now().minusSeconds(60);
        send("TestLedgerDoesNotAddUp", "critical", started, null);

        JsonNode firing = awaitMail("[CoreBank critical] [FIRING:1] TestLedgerDoesNotAddUp");
        List<String> to = new ArrayList<>();
        firing.get("To").forEach(address -> to.add(address.get("Address").asString()));
        assertThat(to).containsExactlyInAnyOrderElementsOf(RECIPIENTS);
        assertThat(firing.get("From").get("Address").asString()).isEqualTo("corebank-alerts@corebank.local");
        assertThat(body(firing)).contains("Summary of TestLedgerDoesNotAddUp");

        send("TestLedgerDoesNotAddUp", "critical", started, Instant.now());
        awaitMail("[CoreBank critical] [RESOLVED] TestLedgerDoesNotAddUp");
    }

    @Test
    @DisplayName("a warning is mailed, marked as a warning")
    void aWarningIsMailedAsAWarning() throws Exception {
        send("TestOutboxStuck", "warning", Instant.now().minusSeconds(60), null);

        awaitMail("[CoreBank warning] [FIRING:1] TestOutboxStuck");
    }

    private void send(String name, String severity, Instant startsAt, Instant endsAt) throws Exception {
        Map<String, Object> alert = new java.util.LinkedHashMap<>();
        alert.put("labels", Map.of("alertname", name, "severity", severity));
        alert.put("annotations", Map.of("summary", "Summary of " + name));
        alert.put("startsAt", startsAt.toString());
        if (endsAt != null) {
            alert.put("endsAt", endsAt.toString());
        }
        HttpResponse<String> response = http.send(HttpRequest.newBuilder(url(ALERTMANAGER, 9093, "/api/v2/alerts"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(List.of(alert))))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
    }

    /** The one message whose subject starts with this; there must not be two. */
    private JsonNode awaitMail(String subjectStart) {
        return await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(500)).until(() -> {
            List<JsonNode> matching = new ArrayList<>();
            get(url(MAILPIT, 8025, "/api/v1/messages")).get("messages").forEach(message -> {
                if (message.get("Subject").asString().startsWith(subjectStart)) {
                    matching.add(message);
                }
            });
            assertThat(matching).as("mails starting " + subjectStart).hasSizeLessThanOrEqualTo(1);
            return matching.isEmpty() ? null : matching.getFirst();
        }, message -> message != null);
    }

    private String body(JsonNode message) throws Exception {
        return get(url(MAILPIT, 8025, "/api/v1/message/" + message.get("ID").asString())).get("HTML").asString();
    }

    private JsonNode get(URI uri) throws Exception {
        HttpResponse<String> response = http.send(HttpRequest.newBuilder(uri).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return json.readTree(response.body());
    }

    private static URI url(GenericContainer<?> container, int port, String path) {
        return URI.create("http://" + container.getHost() + ":" + container.getMappedPort(port) + path);
    }

    @SuppressWarnings("unchecked")
    private static DockerImageName image(String service) {
        Map<String, Object> compose = new Yaml().load(read("compose.yaml"));
        Map<String, Object> services = (Map<String, Object>) compose.get("services");
        return DockerImageName.parse((String) ((Map<String, Object>) services.get(service)).get("image"));
    }

    private static String withShortWaits(String config) {
        for (String wait : List.of("group_wait: 30s", "group_interval: 2m")) {
            if (!config.contains(wait)) {
                throw new IllegalStateException("alertmanager.yml no longer says '" + wait
                        + "': update AlertDeliveryIT to shorten what it says now");
            }
        }
        return config.replace("group_wait: 30s", "group_wait: 1s").replace("group_interval: 2m", "group_interval: 1s");
    }

    private static String read(String path) {
        try {
            return Files.readString(Path.of(path));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
