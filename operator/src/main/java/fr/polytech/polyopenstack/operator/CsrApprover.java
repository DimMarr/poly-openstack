package fr.polytech.polyopenstack.operator;

import io.fabric8.kubernetes.api.model.certificates.v1.CertificateSigningRequestConditionBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import jakarta.inject.Singleton;

/**
 * Approves a CSR through its {@code /approval} subresource. Only called by
 * {@link CredentialsIssuer} once {@link CsrApprovalPolicy} accepted the request. A bean of its
 * own so that the tests can replace it: the mock API server has no {@code /approval}.
 */
@Singleton
public class CsrApprover {

    final KubernetesClient client;

    public CsrApprover(KubernetesClient client) {
        this.client = client;
    }

    public void approve(String csrName, String username) {
        client.certificates().v1().certificateSigningRequests().withName(csrName)
                .approve(new CertificateSigningRequestConditionBuilder()
                        .withType("Approved").withStatus("True").withReason("PolyOpenStackApproved")
                        .withMessage("Issued by the Poly-OpenStack controller for account " + username)
                        .build());
    }
}
