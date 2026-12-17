package fr.polytech.polyopenstack.api.vms;

import fr.polytech.polyopenstack.api.ApiConfig;
import fr.polytech.polyopenstack.model.PolyOpenStack;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.kubevirt.v1.VirtualMachine;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

/**
 * The {@code VirtualMachine} the API creates (docs/ARCHITECTURE.md section 11.5): flavor as a
 * cluster instancetype, root disk cloned from the image's DataSource on {@code local-path}, pod
 * network in masquerade, SSH key through cloud-init, labels {@code workload} and {@code sg-*} on
 * the template so that they reach the virt-launcher pod.
 */
final class VmSpecs {

    static final String ROOT_DISK = "root";
    static final String CLOUD_INIT_DISK = "cloudinit";
    static final String VOLUME_DISK_PREFIX = "vol-";

    private VmSpecs() {
    }

    static VirtualMachine virtualMachine(KubernetesClient kube, String namespace, VmsResource.CreateVm body,
            List<String> volumes, List<String> securityGroups, ApiConfig.Vms config) {
        String name = body.name();
        String rootDisk = name + VmDtos.ROOT_DISK_SUFFIX;

        Map<String, String> labels = new LinkedHashMap<>();
        labels.put(PolyOpenStack.LABEL_MANAGED_BY, PolyOpenStack.MANAGED_BY_VALUE);
        String owner = PolyOpenStack.namespaceOwner(namespace);
        if (owner != null) {
            labels.put(PolyOpenStack.LABEL_OWNER, owner);
        }
        labels.put(PolyOpenStack.LABEL_WORKLOAD, name);
        Map<String, String> templateLabels = new LinkedHashMap<>(labels);
        securityGroups.forEach(g -> templateLabels.put(PolyOpenStack.LABEL_SECURITY_GROUP_PREFIX + g, "true"));

        List<Object> disks = new ArrayList<>();
        List<Object> podVolumes = new ArrayList<>();
        disks.add(Map.of("name", ROOT_DISK, "disk", Map.of("bus", "virtio")));
        podVolumes.add(Map.of("name", ROOT_DISK, "dataVolume", Map.of("name", rootDisk)));
        disks.add(Map.of("name", CLOUD_INIT_DISK, "disk", Map.of("bus", "virtio")));
        podVolumes.add(Map.of("name", CLOUD_INIT_DISK, "cloudInitNoCloud", Map.of("userData", userData(body.sshPublicKey()))));
        for (String volume : volumes) {
            disks.add(Map.of("name", VOLUME_DISK_PREFIX + volume, "disk", Map.of("bus", "virtio")));
            podVolumes.add(Map.of("name", VOLUME_DISK_PREFIX + volume,
                    "persistentVolumeClaim", Map.of("claimName", volume)));
        }

        Map<String, Object> rootDiskTemplate = Map.of(
                "metadata", Map.of("name", rootDisk, "labels", labels),
                "spec", Map.of(
                        "sourceRef", Map.of("kind", "DataSource", "namespace", PolyOpenStack.IMAGES_NAMESPACE,
                                "name", body.image()),
                        "storage", Map.of(
                                "storageClassName", config.storageClass(),
                                "accessModes", List.of("ReadWriteOnce"),
                                "volumeMode", "Filesystem",
                                "resources", Map.of("requests", Map.of("storage", config.rootDiskSize())))));

        Map<String, Object> vm = Map.of(
                "apiVersion", "kubevirt.io/v1",
                "kind", "VirtualMachine",
                "metadata", Map.of("name", name, "namespace", namespace, "labels", labels),
                "spec", Map.of(
                        "runStrategy", "Always",
                        "instancetype", Map.of("kind", VmsResource.CLUSTER_INSTANCETYPE, "name", body.flavor()),
                        "dataVolumeTemplates", List.of(rootDiskTemplate),
                        "template", Map.of(
                                "metadata", Map.of("labels", templateLabels),
                                "spec", Map.of(
                                        "domain", Map.of("devices", Map.of(
                                                "disks", disks,
                                                "interfaces", List.of(Map.of("name", "default", "masquerade", Map.of(),
                                                        "macAddress", macAddress())))),
                                        "networks", List.of(Map.of("name", "default", "pod", Map.of())),
                                        "volumes", podVolumes))));
        return kube.getKubernetesSerialization().convertValue(vm, VirtualMachine.class);
    }

    /**
     * A random locally administered unicast MAC, kept in the VM for its whole life. Without it
     * KubeVirt generates one at each start, while cloud-init pins Debian's netplan to the first:
     * the guest would have no network after a restart.
     */
    static String macAddress() {
        byte[] b = new byte[5];
        ThreadLocalRandom.current().nextBytes(b);
        return String.format("02:%02x:%02x:%02x:%02x:%02x", b[0], b[1], b[2], b[3], b[4]);
    }

    /**
     * cloud-config adding the key to the image's default user. The key is written as a JSON string,
     * which is valid YAML: its comment cannot inject other cloud-init directives.
     */
    static String userData(String sshPublicKey) {
        String key = sshPublicKey.strip().replace("\\", "\\\\").replace("\"", "\\\"");
        return "#cloud-config\nssh_authorized_keys:\n  - \"" + key + "\"\n";
    }
}
