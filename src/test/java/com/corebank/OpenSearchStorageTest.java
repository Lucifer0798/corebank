package com.corebank;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

/**
 * OpenSearch keeps its index across a restart, in compose and in the cluster.
 *
 * <p>Without storage of its own, every container recreate or pod restart came back empty, and
 * SearchIndexInitializer rebuilt the index by re-sending the whole ledger through the outbox:
 * 67,487 transactions on 2026-12-10, about 45 minutes of search missing history, and all of it
 * through Kafka to insights again. The rebuild stays for a genuinely empty index; this is so a
 * restart is not one.
 */
class OpenSearchStorageTest {

    private static final String DATA = "/usr/share/opensearch/data";

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        return (Map<String, Object>) value;
    }

    @SuppressWarnings("unchecked")
    private static List<Object> list(Object value) {
        return value == null ? List.of() : (List<Object>) value;
    }

    @Test
    @DisplayName("compose keeps OpenSearch's data directory on a named volume")
    void composeKeepsTheIndex() throws IOException {
        Map<String, Object> compose = new Yaml().load(Files.readString(Path.of("compose.yaml")));
        Map<String, Object> opensearch = map(map(compose.get("services")).get("opensearch"));

        List<String> named = list(opensearch.get("volumes")).stream().map(String.class::cast)
                .filter(volume -> volume.endsWith(":" + DATA))
                .map(volume -> volume.substring(0, volume.indexOf(':')))
                .toList();

        // A named volume, declared: a bind mount would pin a host path (and a worktree's, if
        // brought up from one), and an undeclared name is refused by compose.
        assertThat(named).as("a volume mounted at " + DATA).hasSize(1);
        assertThat(named.get(0)).as("a named volume, not a host path").doesNotContain("/").doesNotStartWith(".");
        assertThat(map(compose.get("volumes"))).as("declared at the top level").containsKey(named.get(0));
    }

    @Test
    @DisplayName("the cluster keeps it on a claim, and never runs two OpenSearch pods on it at once")
    void theClusterKeepsTheIndex() throws IOException {
        List<Map<String, Object>> documents = new ArrayList<>();
        for (Object document : new Yaml().loadAll(Files.readString(Path.of("k8s", "opensearch.yaml")))) {
            if (document != null) {
                documents.add(map(document));
            }
        }
        Map<String, Object> deployment = documents.stream()
                .filter(d -> "Deployment".equals(d.get("kind"))).findFirst().orElseThrow();
        List<String> claims = documents.stream().filter(d -> "PersistentVolumeClaim".equals(d.get("kind")))
                .map(d -> (String) map(d.get("metadata")).get("name")).toList();

        Map<String, Object> pod = map(map(map(deployment.get("spec")).get("template")).get("spec"));
        Map<String, Object> container = map(list(pod.get("containers")).get(0));
        String volume = list(container.get("volumeMounts")).stream().map(OpenSearchStorageTest::map)
                .filter(mount -> DATA.equals(mount.get("mountPath")))
                .map(mount -> (String) mount.get("name")).findFirst().orElse(null);
        assertThat(volume).as("a volume mounted at " + DATA).isNotNull();

        String claim = list(pod.get("volumes")).stream().map(OpenSearchStorageTest::map)
                .filter(v -> volume.equals(v.get("name")))
                .map(v -> v.get("persistentVolumeClaim") == null ? null
                        : (String) map(v.get("persistentVolumeClaim")).get("claimName"))
                .findFirst().orElse(null);
        assertThat(claim).as("that volume is a claim, not an emptyDir").isNotNull();
        assertThat(claims).as("a claim this manifest creates").contains(claim);

        // OpenSearch locks its data directory. A rolling update starts the new pod before stopping
        // the old one; the new one cannot take the lock, never turns ready, and the rollout hangs.
        assertThat(map(map(deployment.get("spec")).get("strategy")).get("type")).isEqualTo("Recreate");
        // The image runs as uid/gid 1000, and a fresh disk from most provisioners is root's.
        assertThat(map(pod.get("securityContext")).get("fsGroup")).isEqualTo(1000);
    }
}
