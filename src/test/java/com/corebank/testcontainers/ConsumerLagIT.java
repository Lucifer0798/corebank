package com.corebank.testcontainers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.lifecycle.Startables;
import org.testcontainers.utility.DockerImageName;
import org.yaml.snakeyaml.Yaml;

/**
 * The consumer-lag alerts and the exporter they read agree, on the Kafka this project runs.
 *
 * <p>promtool proves each rule fires on the series it is given, but takes the series' names and
 * labels on trust. This runs compose's kafka-exporter against compose's Kafka, leaves a backlog for
 * one of the application's consumer groups, and checks twenty scrapes running: every {@code kafka_}
 * metric the rules name is in each, with every label they select or group by, and the backlog is
 * the number Kafka itself would give. Each, not one: the exporter's own per-topic total was missing
 * from about a third of scrapes, which is why the rules add up partitions instead. The group has no running consumer, which is the case that matters: a
 * dead consumer reports nothing about itself.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ConsumerLagIT {

    private static final String TOPIC = "corebank.transactions.posted";
    private static final String GROUP = "corebank-insights";

    private final Network network = Network.newNetwork();
    private final KafkaContainer kafka = new KafkaContainer(image("kafka"))
            .withNetwork(network)
            .withListener("kafka:19092");
    private final GenericContainer<?> exporter = new GenericContainer<>(image("kafka-exporter"))
            .withNetwork(network)
            .withCommand("--kafka.server=kafka:19092")
            .withExposedPorts(9308)
            .waitingFor(Wait.forHttp("/metrics").forPort(9308));

    private final HttpClient http = HttpClient.newHttpClient();

    @BeforeAll
    void start() throws Exception {
        kafka.start();
        Startables.deepStart(exporter).join();

        Properties admin = new Properties();
        admin.put(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers());
        try (Admin client = Admin.create(admin)) {
            // Three partitions, as KafkaTopicConfig creates them.
            client.createTopics(List.of(new NewTopic(TOPIC, 3, (short) 1))).all().get();

            Properties producer = new Properties();
            producer.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers());
            producer.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
            producer.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
            try (KafkaProducer<String, String> sender = new KafkaProducer<>(producer)) {
                for (int i = 0; i < 100; i++) {
                    sender.send(new ProducerRecord<>(TOPIC, 0, "TXN-" + i, "{}")).get();
                }
            }

            // Where insights got to before it stopped: 40 of partition 0's 100, nothing on the
            // others to read. Set on the broker as a consumer's commit would set it.
            client.alterConsumerGroupOffsets(GROUP, Map.of(
                    new TopicPartition(TOPIC, 0), new OffsetAndMetadata(40),
                    new TopicPartition(TOPIC, 1), new OffsetAndMetadata(0),
                    new TopicPartition(TOPIC, 2), new OffsetAndMetadata(0))).all().get();
        }
    }

    @Test
    @DisplayName("the exporter reports a stopped group's backlog in every scrape, under the names and labels the rules use")
    void theRulesReadWhatTheExporterPublishes() throws Exception {
        String group = "consumergroup=\"" + GROUP + "\"";
        await().atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofSeconds(2))
                .until(() -> total(scrape(), "kafka_consumergroup_lag", group) == 60);
        Map<String, Set<String>> asked = askedOf(read("observability/alerts.yml"));
        assertThat(asked).as("the rules read the exporter's metrics").isNotEmpty();

        // Every scrape, not one: v1.9.0 leaves its own per-topic kafka_consumergroup_lag_sum out
        // of about one in three, and a series that comes and goes restarts every rule's "for".
        for (int scrape = 1; scrape <= 20; scrape++) {
            List<String> scraped = scrape();
            String which = "scrape " + scrape + " of 20";

            // The numbers kafka-consumer-groups.sh would show: 60 behind, 40 committed.
            assertThat(total(scraped, "kafka_consumergroup_lag", group)).as(which).isEqualTo(60);
            assertThat(total(scraped, "kafka_consumergroup_current_offset", group)).as(which).isEqualTo(40);

            // Every exporter metric the rules name is there, carrying every label they use.
            asked.forEach((metric, labels) -> assertThat(scraped).as(which + ": " + metric + " with " + labels)
                    .anySatisfy(line -> {
                        assertThat(line).startsWith(metric + "{");
                        // The whole name: consumergroup=" contains group=".
                        assertThat(labels).allSatisfy(label -> assertThat(line).containsPattern("[{,]" + label + "=\""));
                    }));
            Thread.sleep(500);
        }
    }

    /** The sum, over partitions, of {@code metric} for this group and topic; 0 when absent. */
    private static long total(List<String> scraped, String metric, String group) {
        return scraped.stream()
                .filter(line -> line.startsWith(metric + "{") && line.contains(group)
                        && line.contains("topic=\"" + TOPIC + "\""))
                .mapToLong(line -> (long) Double.parseDouble(line.substring(line.lastIndexOf(' ') + 1)))
                .sum();
    }

    /**
     * For each {@code kafka_} metric in the rules, the labels selected on it or grouped by around it.
     * {@code job} and {@code instance} are Prometheus's own, added on scraping.
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Set<String>> askedOf(String rulesFile) {
        Pattern metric = Pattern.compile("(kafka_[a-z_]+)(\\{[^}]*})?");
        Pattern selected = Pattern.compile("([a-z_]+)\\s*=~?\\s*\"");
        Pattern grouped = Pattern.compile("by\\s*\\(([^)]*)\\)");
        Map<String, Set<String>> asked = new TreeMap<>();
        Map<String, Object> file = new Yaml().load(rulesFile);
        for (Object group : (List<Object>) file.get("groups")) {
            for (Object rule : (List<Object>) ((Map<String, Object>) group).get("rules")) {
                String expr = (String) ((Map<String, Object>) rule).get("expr");
                Set<String> byLabels = new TreeSet<>();
                Matcher by = grouped.matcher(expr);
                while (by.find()) {
                    for (String label : by.group(1).split(",")) {
                        byLabels.add(label.trim());
                    }
                }
                Matcher found = metric.matcher(expr);
                while (found.find()) {
                    Set<String> labels = asked.computeIfAbsent(found.group(1), name -> new TreeSet<>());
                    labels.addAll(byLabels);
                    if (found.group(2) != null) {
                        Matcher label = selected.matcher(found.group(2));
                        while (label.find()) {
                            labels.add(label.group(1));
                        }
                    }
                }
            }
        }
        asked.values().forEach(labels -> labels.removeAll(Set.of("job", "instance")));
        return asked;
    }

    private List<String> scrape() throws IOException, InterruptedException {
        URI uri = URI.create("http://" + exporter.getHost() + ":" + exporter.getMappedPort(9308) + "/metrics");
        HttpResponse<String> response = http.send(HttpRequest.newBuilder(uri).build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertThat(response.statusCode()).isEqualTo(200);
        return new ArrayList<>(response.body().lines().filter(line -> !line.startsWith("#")).toList());
    }

    @SuppressWarnings("unchecked")
    private static DockerImageName image(String service) {
        Map<String, Object> compose = new Yaml().load(read("compose.yaml"));
        Map<String, Object> services = (Map<String, Object>) compose.get("services");
        Map<String, Object> definition = (Map<String, Object>) services.get(service);
        if (definition == null) {
            throw new IllegalStateException("compose.yaml has no " + service + " service");
        }
        return DockerImageName.parse((String) definition.get("image"));
    }

    private static String read(String path) {
        try {
            return Files.readString(Path.of(path));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
