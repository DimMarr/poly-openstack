package fr.polytech.polyopenstack.operator;

import io.javaoperatorsdk.operator.api.config.LeaderElectionConfiguration;
import io.javaoperatorsdk.operator.api.config.LeaderElectionConfigurationBuilder;
import jakarta.enterprise.inject.Produces;
import jakarta.inject.Singleton;

/**
 * Single active controller instance (docs/adr/0005-polyuser-controller.md). The Lease lives in the
 * namespace of the pod; quarkus-operator-sdk only activates it in the profiles listed by
 * {@code quarkus.operator-sdk.activate-leader-election-for-profiles} ({@code prod}).
 */
public class LeaderElection {

    public static final String LEASE_NAME = "polyopenstack-operator";

    @Produces
    @Singleton
    LeaderElectionConfiguration leaderElection() {
        return LeaderElectionConfigurationBuilder.aLeaderElectionConfiguration(LEASE_NAME).build();
    }
}
