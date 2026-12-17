package com.corebank;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

/**
 * A Deployment on a single-writer claim stops its old pod before starting the new one.
 *
 * <p>A Deployment with no strategy rolls: the new pod starts while the old one still runs. On a
 * single-node cluster (kind, which this project deploys to) ReadWriteOnce does not keep the two
 * apart, since it limits nodes, not pods, so both mount the same directory. For Postgres that is
 * two postmasters on one data directory: postmaster.pid does not stop it, because each is PID 1
 * in its own container and Postgres takes a lock held by PID 1 to be its own stale one. On a
 * multi-node cluster the new pod instead waits in ContainerCreating for a volume that never
 * detaches, and the rollout never finishes. Recreate avoids both.
 */
class SingleWriterRolloutTest {

    /** Access modes that let only one node (or one pod) use the claim at a time. */
    private static final List<String> SINGLE_WRITER = List.of("ReadWriteOnce", "ReadWriteOncePod");

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        return value == null ? Map.of() : (Map<String, Object>) value;
    }

    @SuppressWarnings("unchecked")
    private static List<Object> list(Object value) {
        return value == null ? List.of() : (List<Object>) value;
    }

    private static String name(Map<String, Object> resource) {
        return (String) map(resource.get("metadata")).get("name");
    }

    private static List<Map<String, Object>> manifests() throws IOException {
        List<Map<String, Object>> resources = new ArrayList<>();
        try (Stream<Path> files = Files.list(Path.of("k8s"))) {
            for (Path file : files.filter(f -> f.toString().endsWith(".yaml")).sorted().toList()) {
                for (Object document : new Yaml().loadAll(Files.readString(file))) {
                    if (document != null) {
                        resources.add(map(document));
                    }
                }
            }
        }
        return resources;
    }

    @Test
    @DisplayName("every Deployment on a ReadWriteOnce claim in k8s/ uses the Recreate strategy")
    void singleWriterClaimsAreRecreated() throws IOException {
        List<Map<String, Object>> resources = manifests();

        Map<String, List<Object>> accessModes = new HashMap<>();
        resources.stream().filter(r -> "PersistentVolumeClaim".equals(r.get("kind")))
                .forEach(claim -> accessModes.put(name(claim), list(map(claim.get("spec")).get("accessModes"))));

        // Deployment name -> its strategy type, for every Deployment that holds a single-writer claim.
        Map<String, Object> strategies = new TreeMap<>();
        List<String> unknownClaims = new ArrayList<>();
        for (Map<String, Object> deployment : resources) {
            if (!"Deployment".equals(deployment.get("kind"))) {
                continue;
            }
            Map<String, Object> spec = map(deployment.get("spec"));
            // A claim listed in the pod's volumes is attached whether or not a container mounts it.
            List<Object> volumes = list(map(map(spec.get("template")).get("spec")).get("volumes"));
            for (Object volume : volumes) {
                Object claimName = map(map(volume).get("persistentVolumeClaim")).get("claimName");
                if (claimName == null) {
                    continue;
                }
                List<Object> modes = accessModes.get(claimName);
                if (modes == null) {
                    // Defined elsewhere, its access mode unknown here: say so rather than pass it.
                    unknownClaims.add(name(deployment) + " -> " + claimName);
                } else if (modes.stream().anyMatch(SINGLE_WRITER::contains)) {
                    strategies.put(name(deployment), map(spec.get("strategy")).getOrDefault("type", "RollingUpdate (default)"));
                }
            }
        }

        assertThat(unknownClaims).as("claims mounted by a Deployment but not defined in k8s/").isEmpty();
        // So a parsing slip that finds nothing cannot pass: these three are known to hold one.
        assertThat(strategies).as("Deployments on a single-writer claim").containsKeys("postgres", "opensearch", "insights");
        assertThat(strategies).as("strategy of each Deployment on a single-writer claim")
                .allSatisfy((deployment, type) -> assertThat(type).as(deployment).isEqualTo("Recreate"));
    }
}
