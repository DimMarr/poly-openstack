package fr.polytech.polyopenstack.model;

import io.fabric8.kubernetes.api.model.Condition;
import java.util.ArrayList;
import java.util.List;

public class PolyUserStatus {

    public enum Phase { Pending, Ready, Error }

    public Phase phase = Phase.Pending;
    /** Readable reason of an {@code Error} phase, empty otherwise. */
    public String message;
    /** {@code user-<name>}; absent for an admin. */
    public String namespace;
    /** Secret holding the kubeconfig, in {@link #namespace} or, for an admin, in the system namespace. */
    public String kubeconfigSecret;
    public String certificateNotAfter;
    public Long observedGeneration;
    public List<Condition> conditions = new ArrayList<>();
}
