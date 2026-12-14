package fr.polytech.polyopenstack.model;

import io.fabric8.kubernetes.api.model.Condition;
import java.util.ArrayList;
import java.util.List;

public class PolyUserStatus {

    public enum Phase { Pending, Ready, Error }

    public Phase phase = Phase.Pending;
    public String namespace;
    public String kubeconfigSecret;
    public String certificateNotAfter;
    public Long observedGeneration;
    public List<Condition> conditions = new ArrayList<>();
}
