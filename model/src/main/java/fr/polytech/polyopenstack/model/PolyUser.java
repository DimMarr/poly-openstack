package fr.polytech.polyopenstack.model;

import io.fabric8.crd.generator.annotation.AdditionalPrinterColumn;
import io.fabric8.generator.annotation.ValidationRule;
import io.fabric8.kubernetes.api.model.Namespaced;
import io.fabric8.kubernetes.client.CustomResource;
import io.fabric8.kubernetes.model.annotation.Group;
import io.fabric8.kubernetes.model.annotation.ShortNames;
import io.fabric8.kubernetes.model.annotation.Version;

/**
 * A PolyOpenStack account. Cluster-scoped: it intentionally does not implement {@link Namespaced}.
 * The name check is a CEL rule on the root object, the only place where {@code metadata.name} is
 * visible to the schema.
 */
@Group(PolyOpenStack.GROUP)
@Version("v1")
@ShortNames("pu")
@ValidationRule(value = "self.metadata.name.matches('" + PolyOpenStack.USERNAME_PATTERN + "')",
        message = "The account name must be 2 to 31 characters: lowercase letters, digits and '-',"
                + " starting with a letter and not ending with '-'.",
        reason = "FieldValueInvalid")
@AdditionalPrinterColumn(name = "Role", jsonPath = ".spec.role", type = AdditionalPrinterColumn.Type.STRING)
@AdditionalPrinterColumn(name = "Suspended", jsonPath = ".spec.suspended", type = AdditionalPrinterColumn.Type.BOOLEAN)
@AdditionalPrinterColumn(name = "Phase", jsonPath = ".status.phase", type = AdditionalPrinterColumn.Type.STRING)
@AdditionalPrinterColumn(name = "Namespace", jsonPath = ".status.namespace", type = AdditionalPrinterColumn.Type.STRING)
@AdditionalPrinterColumn(name = "Age", jsonPath = ".metadata.creationTimestamp", type = AdditionalPrinterColumn.Type.DATE)
public class PolyUser extends CustomResource<PolyUserSpec, PolyUserStatus> {
}
