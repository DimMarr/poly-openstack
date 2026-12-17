package fr.polytech.polyopenstack.api.network;

import fr.polytech.polyopenstack.api.resources.Target;
import fr.polytech.polyopenstack.api.vms.VmDtos;
import fr.polytech.polyopenstack.api.workloads.Workloads;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.kubevirt.v1.VirtualMachine;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** The VMs and workloads of a namespace with the labels of their pods, which policies and Services select. */
record Members(List<Member> all) {

    record Member(Target target, Map<String, String> labels) {
    }

    static Members of(KubernetesClient kube, String ns) {
        List<Member> result = new ArrayList<>();
        kube.resources(VirtualMachine.class).inNamespace(ns).list().getItems().forEach(vm -> result.add(
                new Member(new Target(Target.VM, vm.getMetadata().getName()), VmDtos.templateLabels(vm))));
        kube.apps().deployments().inNamespace(ns).list().getItems().forEach(d -> result.add(
                new Member(new Target(Target.WORKLOAD, d.getMetadata().getName()), labels(d.getSpec().getTemplate().getMetadata()))));
        kube.pods().inNamespace(ns).list().getItems().stream().filter(Workloads::single).forEach(p -> result.add(
                new Member(new Target(Target.WORKLOAD, p.getMetadata().getName()), labels(p.getMetadata()))));
        return new Members(result);
    }

    List<Member> matching(Map<String, String> selector) {
        return all.stream().filter(m -> m.labels().entrySet().containsAll(selector.entrySet())).toList();
    }

    private static Map<String, String> labels(ObjectMeta meta) {
        return meta == null || meta.getLabels() == null ? Map.of() : meta.getLabels();
    }
}
