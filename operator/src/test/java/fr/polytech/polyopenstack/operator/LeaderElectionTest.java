package fr.polytech.polyopenstack.operator;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import io.fabric8.kubernetes.api.model.authorization.v1.ResourceRuleBuilder;
import io.fabric8.kubernetes.api.model.authorization.v1.SelfSubjectRulesReviewBuilder;
import io.fabric8.kubernetes.api.model.coordination.v1.Lease;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.kubernetes.client.KubernetesServer;
import io.quarkus.test.kubernetes.client.WithKubernetesTestServer;
import jakarta.inject.Inject;
import java.time.Duration;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

/** With leader election on (as in prod), the controller takes the polyopenstack-operator Lease. */
@QuarkusTest
@WithKubernetesTestServer(setup = LeaderElectionTest.LeaseRights.class)
@TestProfile(LeaderElectionTest.LeaderElectionOn.class)
class LeaderElectionTest {

    public static class LeaderElectionOn implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("quarkus.operator-sdk.activate-leader-election-for-profiles", "test");
        }
    }

    /**
     * JOSDK checks its Lease rights with a SelfSubjectRulesReview, which the mock server does not
     * implement: answer with the rights the chart grants (templates/rbac-operator.yaml).
     */
    public static class LeaseRights implements Consumer<KubernetesServer> {
        @Override
        public void accept(KubernetesServer server) {
            server.expect().post().withPath("/apis/authorization.k8s.io/v1/selfsubjectrulesreviews")
                    .andReturn(201, new SelfSubjectRulesReviewBuilder().withNewStatus()
                            .withIncomplete(false)
                            .withResourceRules(new ResourceRuleBuilder()
                                    .withApiGroups("coordination.k8s.io")
                                    .withResources("leases")
                                    .withVerbs("get", "list", "watch", "create", "update", "patch")
                                    .build())
                            .endStatus().build())
                    .always();
        }
    }

    @Inject
    KubernetesClient client;

    @Test
    void takesTheLease() {
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
            Lease lease = client.leases().inNamespace(client.getNamespace()).withName(LeaderElection.LEASE_NAME).get();
            assertNotNull(lease, "lease not created yet");
            assertNotNull(lease.getSpec().getHolderIdentity());
        });
    }
}
