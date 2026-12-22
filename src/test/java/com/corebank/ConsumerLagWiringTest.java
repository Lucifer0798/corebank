package com.corebank;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import org.yaml.snakeyaml.Yaml;

/**
 * The consumer-lag alerts watch every consumer this project runs, through an exporter that runs
 * wherever the rest of it does.
 *
 * <p>The rules only look at the application's consumer groups, so a group renamed in code, or a new
 * listener in a group the pattern misses, would fall behind with nothing to say so. And the
 * exporter is scraped in both compose and the cluster: KubernetesPrometheusTest keeps the cluster's
 * Service in step with prometheus.yml; this keeps the cluster running what compose runs.
 */
class ConsumerLagWiringTest {

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        return (Map<String, Object>) value;
    }

    @SuppressWarnings("unchecked")
    private static List<Object> list(Object value) {
        return value == null ? List.of() : (List<Object>) value;
    }

    /** Every consumer group the application's listeners and spending insights read as. */
    private static Set<String> consumerGroups() throws Exception {
        Set<String> groups = new TreeSet<>();
        ClassPathScanningCandidateComponentProvider scanner = new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AnnotationTypeFilter(Component.class));
        for (BeanDefinition candidate : scanner.findCandidateComponents("com.corebank")) {
            for (Method method : Class.forName(candidate.getBeanClassName()).getDeclaredMethods()) {
                KafkaListener listener = method.getAnnotation(KafkaListener.class);
                if (listener != null) {
                    groups.add(listener.groupId());
                }
            }
        }
        Matcher insights = Pattern.compile("kafka_group_id: str = \"([^\"]+)\"")
                .matcher(Files.readString(Path.of("insights", "app", "config.py")));
        assertThat(insights.find()).as("insights' default consumer group in insights/app/config.py").isTrue();
        groups.add(insights.group(1));
        return groups;
    }

    @Test
    @DisplayName("every consumer group the application and insights read as is one the lag rules watch")
    @SuppressWarnings("unchecked")
    void theRulesWatchEveryGroup() throws Exception {
        Set<String> patterns = new TreeSet<>();
        Map<String, Object> file = new Yaml().load(Files.readString(Path.of("observability", "alerts.yml")));
        for (Object group : list(file.get("groups"))) {
            for (Object rule : list(map(group).get("rules"))) {
                Matcher selector = Pattern.compile("consumergroup=~\"([^\"]+)\"").matcher((String) map(rule).get("expr"));
                while (selector.find()) {
                    patterns.add(selector.group(1));
                }
            }
        }
        Set<String> groups = consumerGroups();

        // notifications, search (both topics in one group) and insights.
        assertThat(groups).contains("corebank-app", "corebank-search-indexer", "corebank-insights");
        assertThat(patterns).as("the rules' consumer group pattern").hasSize(1);
        // Prometheus anchors a regex at both ends, as matches() does.
        Pattern watched = Pattern.compile(patterns.iterator().next());
        assertThat(groups).allSatisfy(group -> assertThat(watched.matcher(group).matches()).as(group).isTrue());
        assertThat(watched.matcher("console-consumer-41520").matches()).as("an ad-hoc group").isFalse();
    }

    @Test
    @DisplayName("the cluster runs the exporter compose runs, against the same Kafka, and Prometheus scrapes it in both")
    void theExporterRunsInBoth() throws IOException {
        Map<String, Object> compose = new Yaml().load(Files.readString(Path.of("compose.yaml")));
        Map<String, Object> exporter = map(map(compose.get("services")).get("kafka-exporter"));
        assertThat(exporter).as("compose's kafka-exporter service").isNotNull();
        assertThat(list(exporter.get("command"))).contains("--kafka.server=kafka:9092");

        List<Map<String, Object>> documents = new ArrayList<>();
        for (Object document : new Yaml().loadAll(Files.readString(Path.of("k8s", "kafka-exporter.yaml")))) {
            if (document != null) {
                documents.add(map(document));
            }
        }
        Map<String, Object> deployment = documents.stream()
                .filter(d -> "Deployment".equals(d.get("kind"))).findFirst().orElseThrow();
        Map<String, Object> container = map(list(map(map(map(deployment.get("spec")).get("template"))
                .get("spec")).get("containers")).get(0));
        assertThat(container.get("image")).isEqualTo(exporter.get("image"));
        assertThat(list(container.get("args"))).contains("--kafka.server=kafka:9092");

        String kustomization = Files.readString(Path.of("k8s", "kustomization.yaml"));
        assertThat(kustomization).contains("- kafka-exporter.yaml");

        Map<String, Object> prometheus = new Yaml().load(Files.readString(Path.of("observability", "prometheus.yml")));
        List<String> targets = new ArrayList<>();
        for (Object job : list(prometheus.get("scrape_configs"))) {
            if ("kafka".equals(map(job).get("job_name"))) {
                for (Object group : list(map(job).get("static_configs"))) {
                    list(map(group).get("targets")).forEach(target -> targets.add((String) target));
                }
            }
        }
        assertThat(targets).as("the kafka job, which the rules' job=\"kafka\" reads").containsExactly("kafka-exporter:9308");
    }
}
