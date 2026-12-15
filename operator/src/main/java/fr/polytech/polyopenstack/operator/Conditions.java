package fr.polytech.polyopenstack.operator;

import fr.polytech.polyopenstack.model.PolyUserStatus;
import io.fabric8.kubernetes.api.model.Condition;
import io.fabric8.kubernetes.api.model.ConditionBuilder;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;

/** The conditions of a PolyUser status, one per reconciliation step (docs/ARCHITECTURE.md 8.2). */
final class Conditions {

    static final String NAMESPACE_READY = "NamespaceReady";
    static final String QUOTA_READY = "QuotaReady";
    static final String RBAC_READY = "RbacReady";
    static final String NETWORK_READY = "NetworkReady";
    static final String CREDENTIALS_READY = "CredentialsReady";

    private final PolyUserStatus status;
    private final Long generation;

    Conditions(PolyUserStatus status, Long generation) {
        this.status = status;
        this.generation = generation;
        if (status.conditions == null) {
            status.conditions = new ArrayList<>();
        }
    }

    /** Drops the conditions of steps that no longer apply (role change). */
    void retainOnly(Collection<String> types) {
        status.conditions.removeIf(c -> !types.contains(c.getType()));
    }

    /** Sets a condition; its transition time only changes with its status. */
    void set(String type, String value, String reason, String message) {
        Condition previous = status.conditions.stream()
                .filter(c -> type.equals(c.getType())).findFirst().orElse(null);
        String transition = previous != null && Objects.equals(previous.getStatus(), value)
                ? previous.getLastTransitionTime()
                : Instant.now().truncatedTo(ChronoUnit.SECONDS).toString();
        Condition condition = new ConditionBuilder()
                .withType(type).withStatus(value).withReason(reason).withMessage(message)
                .withObservedGeneration(generation).withLastTransitionTime(transition)
                .build();
        List<Condition> conditions = status.conditions;
        int index = conditions.indexOf(previous);
        if (index >= 0) {
            conditions.set(index, condition);
        } else {
            conditions.add(condition);
        }
    }
}
