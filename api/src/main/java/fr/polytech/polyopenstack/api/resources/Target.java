package fr.polytech.polyopenstack.api.resources;

import fr.polytech.polyopenstack.api.error.ApiException;
import org.eclipse.microprofile.openapi.annotations.media.Schema;

/** The VM or workload a volume, a security group or an exposure applies to. */
@Schema(name = "Target")
public record Target(
        @Schema(description = "vm or workload", enumeration = {Target.VM, Target.WORKLOAD}) String kind, String name) {

    public static final String VM = "vm";
    public static final String WORKLOAD = "workload";

    /** 400 INVALID unless the target is complete; whether it exists is checked later. */
    public static Target require(Target target) {
        if (target == null || target.name() == null || !VM.equals(target.kind()) && !WORKLOAD.equals(target.kind())) {
            throw ApiException.invalid("target", "Cible invalide : {kind: vm ou workload, name}.");
        }
        return target;
    }

    public boolean isVm() {
        return VM.equals(kind);
    }

    /** How the target is named in messages. */
    public String label() {
        return (isVm() ? "la machine virtuelle " : "le conteneur ") + name;
    }
}
