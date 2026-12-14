package fr.polytech.polyopenstack.operator;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import fr.polytech.polyopenstack.model.PolyUser;
import fr.polytech.polyopenstack.model.PolyUserSpec;
import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.kubernetes.client.WithKubernetesTestServer;
import jakarta.inject.Inject;
import java.time.Duration;
import org.junit.jupiter.api.Test;

/**
 * Sample reconciliation test: the operator runs against the fabric8 mock API server (CRUD mode),
 * so controller logic is tested without a cluster.
 */
@QuarkusTest
@WithKubernetesTestServer
class PolyUserReconcilerTest {

    @Inject
    KubernetesClient client;

    @Test
    void reconcileReportsTheObservedGeneration() {
        PolyUser user = new PolyUser();
        user.setMetadata(new ObjectMetaBuilder().withName("alice").build());
        user.setSpec(new PolyUserSpec());
        client.resource(user).create();

        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
            PolyUser current = client.resources(PolyUser.class).withName("alice").get();
            assertNotNull(current.getStatus(), "status not written yet");
            assertEquals(current.getMetadata().getGeneration(), current.getStatus().observedGeneration);
        });
    }
}
