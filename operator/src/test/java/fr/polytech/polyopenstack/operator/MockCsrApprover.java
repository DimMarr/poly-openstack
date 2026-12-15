package fr.polytech.polyopenstack.operator;

import io.fabric8.kubernetes.api.model.certificates.v1.CertificateSigningRequest;
import io.fabric8.kubernetes.api.model.certificates.v1.CertificateSigningRequestConditionBuilder;
import io.fabric8.kubernetes.api.model.certificates.v1.CertificateSigningRequestStatus;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.quarkus.test.Mock;
import jakarta.inject.Singleton;

/** The mock API server has no {@code /approval} subresource: write the condition through {@code /status}. */
@Mock
@Singleton
public class MockCsrApprover extends CsrApprover {

    public MockCsrApprover(KubernetesClient client) {
        super(client);
    }

    @Override
    public void approve(String csrName, String username) {
        var csrs = client.certificates().v1().certificateSigningRequests();
        CertificateSigningRequest csr = csrs.withName(csrName).get();
        csr.setStatus(new CertificateSigningRequestStatus());
        csr.getStatus().getConditions().add(new CertificateSigningRequestConditionBuilder()
                .withType("Approved").withStatus("True").withReason("PolyOpenStackApproved").build());
        csrs.resource(csr).updateStatus();
    }
}
