package com.corebank;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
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
import org.yaml.snakeyaml.Yaml;

/**
 * Alerts reach Alertmanager, and Alertmanager runs the same way everywhere it runs.
 *
 * <p>test-alertmanager.sh checks the config itself and AlertDeliveryIT that mail arrives; both run
 * one copy of it. This keeps compose, the cluster, CI and both deploy paths on that copy: a version
 * bumped in one place, a variable compose stopped passing, or a deploy path that stopped loading the
 * real files would each leave alerts silently undelivered somewhere.
 */
class AlertmanagerWiringTest {

    private static String read(String path) throws IOException {
        return Files.readString(Path.of(path));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        return (Map<String, Object>) value;
    }

    @SuppressWarnings("unchecked")
    private static List<Object> list(Object value) {
        return (List<Object>) value;
    }

    private static Map<String, Object> composeService(String name) throws IOException {
        Map<String, Object> compose = new Yaml().load(read("compose.yaml"));
        return map(map(compose.get("services")).get(name));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> clusterContainer(String deployment) throws IOException {
        for (Object document : new Yaml().loadAll(read("k8s/alertmanager.yaml"))) {
            Map<String, Object> manifest = (Map<String, Object>) document;
            if ("Deployment".equals(manifest.get("kind"))
                    && deployment.equals(map(manifest.get("metadata")).get("name"))) {
                Map<String, Object> pod = map(map(map(manifest.get("spec")).get("template")).get("spec"));
                return map(list(pod.get("containers")).getFirst());
            }
        }
        throw new AssertionError("k8s/alertmanager.yaml has no Deployment " + deployment);
    }

    @Test
    @DisplayName("Prometheus sends what fires to Alertmanager")
    void prometheusSendsToAlertmanager() throws IOException {
        Map<String, Object> config = new Yaml().load(read("observability/prometheus.yml"));
        List<String> targets = new ArrayList<>();
        for (Object alertmanager : list(map(config.get("alerting")).get("alertmanagers"))) {
            for (Object group : list(map(alertmanager).get("static_configs"))) {
                for (Object target : list(map(group).get("targets"))) {
                    targets.add((String) target);
                }
            }
        }
        // Resolves in compose by service name, and in the cluster by the Service KubernetesPrometheusTest
        // checks every target against.
        assertThat(targets).containsExactly("alertmanager:9093");
        assertThat(composeService("alertmanager")).isNotNull();
    }

    @Test
    @DisplayName("compose, the cluster and CI run the same Alertmanager and Mailpit")
    void everywhereRunsTheSameImages() throws IOException {
        String alertmanager = (String) composeService("alertmanager").get("image");
        String mailpit = (String) composeService("mailpit").get("image");

        assertThat(clusterContainer("alertmanager").get("image")).isEqualTo(alertmanager);
        assertThat(clusterContainer("mailpit").get("image")).isEqualTo(mailpit);
        assertThat(read(".github/workflows/ci.yml")).contains("--entrypoint sh " + alertmanager
                + " /etc/alertmanager/test-alertmanager.sh");
    }

    @Test
    @DisplayName("compose and the cluster both start Alertmanager through the script that fills in the mail server")
    void everywhereStartsThroughTheScript() throws IOException {
        List<String> start = List.of("sh", "/etc/alertmanager/alertmanager-start.sh");
        assertThat(list(composeService("alertmanager").get("entrypoint"))).isEqualTo(start);
        assertThat(list(clusterContainer("alertmanager").get("command"))).isEqualTo(start);

        assertThat(list(composeService("alertmanager").get("volumes"))).contains(
                "./observability/alertmanager.yml:/etc/alertmanager/alertmanager.yml:ro",
                "./observability/alertmanager-start.sh:/etc/alertmanager/alertmanager-start.sh:ro");
    }

    @Test
    @DisplayName("compose passes on every mail setting the start script reads")
    void composePassesEverySetting() throws IOException {
        Set<String> read = new TreeSet<>();
        Matcher variable = Pattern.compile("\\$\\{(ALERT_[A-Z_]+)").matcher(read("observability/alertmanager-start.sh"));
        while (variable.find()) {
            read.add(variable.group(1));
        }
        // Set by the script itself, never by whoever runs it.
        read.remove("ALERT_SMTP_PASSWORD_FILE");

        assertThat(read).contains("ALERT_EMAIL_TO", "ALERT_SMTP_HOST", "ALERT_SMTP_PASSWORD");
        assertThat(map(composeService("alertmanager").get("environment")).keySet()).containsExactlyInAnyOrderElementsOf(read);
    }

    @Test
    @DisplayName("the default mail server is the Mailpit that compose and the cluster run")
    void theDefaultIsTheLocalMailpit() throws IOException {
        assertThat(read("observability/alertmanager-start.sh")).contains("ALERT_SMTP_HOST=mailpit:1025");
        assertThat(composeService("mailpit")).isNotNull();
        assertThat(read("k8s/alertmanager.yaml")).contains("name: mailpit").contains("port: 1025");
        assertThat(list(new Yaml().<Map<String, Object>>load(read("k8s/kustomization.yaml")).get("resources")))
                .contains("alertmanager.yaml");
    }

    @Test
    @DisplayName("both ways of deploying load Alertmanager's config from observability/, the files CI checks")
    void bothDeployPathsLoadTheRealFiles() throws IOException {
        for (String deployPath : List.of("k8s/deploy.sh", "terraform/main.tf")) {
            String script = read(deployPath).replace("\\\n", " ").replace("\\\r\n", " ");
            assertThat(script).as(deployPath)
                    .contains("create configmap alertmanager-config")
                    .contains("--from-file=alertmanager.yml=observability/alertmanager.yml")
                    .contains("--from-file=alertmanager-start.sh=observability/alertmanager-start.sh")
                    .contains("rollout restart deployment/prometheus")
                    .containsPattern("rollout restart deployment/(prometheus )?(deployment/)?alertmanager");
        }
    }
}
