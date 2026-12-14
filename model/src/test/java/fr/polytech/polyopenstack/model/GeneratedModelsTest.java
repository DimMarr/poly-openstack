package fr.polytech.polyopenstack.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.cilium.v2.CiliumClusterwideNetworkPolicy;
import io.cilium.v2.CiliumNetworkPolicy;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.Namespaced;
import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;
import io.fabric8.kubernetes.client.utils.Serialization;
import io.kubevirt.cdi.v1beta1.DataSource;
import io.kubevirt.cdi.v1beta1.DataVolume;
import io.kubevirt.instancetype.v1beta1.VirtualMachineClusterInstancetype;
import io.kubevirt.v1.VirtualMachine;
import io.kubevirt.v1.VirtualMachineInstance;
import io.kubevirt.v1.VirtualMachineInstanceMigration;
import io.kubevirt.v1.VirtualMachineSpec;
import io.kubevirt.v1.virtualmachinespec.Instancetype;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.jboss.jandex.DotName;
import org.jboss.jandex.Index;
import org.jboss.jandex.IndexReader;
import org.junit.jupiter.api.Test;

/** The models generated from the vendored CRDs (src/main/crds) are usable and indexed. */
class GeneratedModelsTest {

    private static final List<Class<? extends HasMetadata>> GENERATED = List.of(
            VirtualMachine.class, VirtualMachineInstance.class, VirtualMachineInstanceMigration.class,
            VirtualMachineClusterInstancetype.class, DataVolume.class, DataSource.class,
            CiliumNetworkPolicy.class, CiliumClusterwideNetworkPolicy.class);

    @Test
    void typesCarryTheirApiCoordinates() {
        assertEquals("kubevirt.io/v1", HasMetadata.getApiVersion(VirtualMachine.class));
        assertEquals("virtualmachineinstancemigrations", HasMetadata.getPlural(VirtualMachineInstanceMigration.class));
        assertEquals("instancetype.kubevirt.io/v1beta1", HasMetadata.getApiVersion(VirtualMachineClusterInstancetype.class));
        assertEquals("cdi.kubevirt.io/v1beta1", HasMetadata.getApiVersion(DataVolume.class));
        assertEquals("cilium.io/v2", HasMetadata.getApiVersion(CiliumNetworkPolicy.class));

        assertTrue(Namespaced.class.isAssignableFrom(VirtualMachine.class));
        assertTrue(Namespaced.class.isAssignableFrom(CiliumNetworkPolicy.class));
        assertFalse(Namespaced.class.isAssignableFrom(CiliumClusterwideNetworkPolicy.class));
        assertFalse(Namespaced.class.isAssignableFrom(VirtualMachineClusterInstancetype.class));
    }

    @Test
    void virtualMachineRoundTripsThroughYaml() {
        Instancetype flavor = new Instancetype();
        flavor.setKind("VirtualMachineClusterInstancetype");
        flavor.setName("polyopenstack-small");
        VirtualMachineSpec spec = new VirtualMachineSpec();
        spec.setRunStrategy("Always");
        spec.setInstancetype(flavor);
        VirtualMachine vm = new VirtualMachine();
        vm.setMetadata(new ObjectMetaBuilder().withName("vm1").withNamespace("user-alice").build());
        vm.setSpec(spec);

        String yaml = Serialization.asYaml(vm);
        assertTrue(yaml.contains("apiVersion: \"kubevirt.io/v1\""), yaml);
        VirtualMachine read = Serialization.unmarshal(yaml, VirtualMachine.class);
        assertEquals("Always", read.getSpec().getRunStrategy());
        assertEquals("polyopenstack-small", read.getSpec().getInstancetype().getName());
    }

    @Test
    void generatedTypesAreInTheJandexIndex() throws Exception {
        Path idx = Path.of("target", "classes", "META-INF", "jandex.idx");
        assertTrue(Files.exists(idx), "jandex-maven-plugin did not run");
        Index index;
        try (InputStream in = Files.newInputStream(idx)) {
            index = new IndexReader(in).read();
        }
        for (Class<?> type : GENERATED) {
            assertNotNull(index.getClassByName(DotName.createSimple(type.getName())), type.getName());
        }
        assertNotNull(index.getClassByName(DotName.createSimple(PolyUser.class.getName())));
    }
}
