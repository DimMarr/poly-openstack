package fr.polytech.polyopenstack.api.resources;

import fr.polytech.polyopenstack.api.error.ApiException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** Validation rules shared by the endpoints that create VMs, workloads and volumes. */
public final class Names {

    /** A new VM, workload or volume: a DNS label that leaves room for {@code <vm>-root} or {@code vol-<volume>}. */
    public static final Pattern NAME = Pattern.compile("^[a-z]([-a-z0-9]{0,38}[a-z0-9])?$");
    public static final String NAME_MESSAGE = "Nom invalide : minuscules, chiffres et tirets, 40 caractères au plus, "
            + "commençant par une lettre.";
    public static final Pattern REFERENCE = Pattern.compile("^[a-z0-9]([-a-z0-9]{0,61}[a-z0-9])?$");
    /** Any Kubernetes object name: a DNS subdomain (e.g. u1.medium, or a VM made with kubectl). */
    public static final Pattern OBJECT_NAME = Pattern.compile("^[a-z0-9]([-a-z0-9.]{0,251}[a-z0-9])?$");

    private static final int MAX_VOLUME = 58;
    private static final int MAX_SECURITY_GROUP = 60; // its label name sg-<name> has at most 63 characters

    private Names() {
    }

    /** A volume that can be attached: its pod volume {@code vol-<name>} must be a DNS label. */
    public static boolean validVolume(String name) {
        return name != null && name.length() <= MAX_VOLUME && REFERENCE.matcher(name).matches();
    }

    public static boolean validSecurityGroup(String name) {
        return name != null && name.length() <= MAX_SECURITY_GROUP && REFERENCE.matcher(name).matches();
    }

    /** Adds an error to {@code fields} if a security group name is invalid. */
    public static void checkSecurityGroups(List<String> groups, Map<String, Object> fields) {
        for (String g : groups == null ? List.<String>of() : groups) {
            if (!validSecurityGroup(g)) {
                fields.put("securityGroups", "Nom de groupe de sécurité invalide : " + g + ".");
            }
        }
    }

    public static List<String> distinct(List<String> values) {
        return values == null ? List.of() : new ArrayList<>(new LinkedHashSet<>(values));
    }

    /** 400 INVALID listing every invalid field, if there is one. */
    public static void throwIfInvalid(Map<String, Object> fields) {
        if (!fields.isEmpty()) {
            throw new ApiException(400, "INVALID", "Requête invalide : " + String.join(", ", fields.keySet()) + ".",
                    Map.of("fields", fields));
        }
    }
}
