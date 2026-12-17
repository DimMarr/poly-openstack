package fr.polytech.polyopenstack.api.workloads;

import fr.polytech.polyopenstack.api.error.ApiException;
import fr.polytech.polyopenstack.api.volumes.VolumeDtos.AttachmentView;
import fr.polytech.polyopenstack.api.volumes.VolumeDtos.Effect;
import fr.polytech.polyopenstack.api.volumes.Volumes;
import fr.polytech.polyopenstack.api.volumes.Volumes.Consumer;
import fr.polytech.polyopenstack.api.volumes.VolumesResource;
import io.fabric8.kubernetes.api.model.Container;
import io.fabric8.kubernetes.api.model.PersistentVolumeClaim;
import io.fabric8.kubernetes.api.model.PodSpec;
import io.fabric8.kubernetes.api.model.PodSpecBuilder;
import io.fabric8.kubernetes.api.model.Volume;
import io.fabric8.kubernetes.api.model.VolumeBuilder;
import io.fabric8.kubernetes.api.model.VolumeMount;
import io.fabric8.kubernetes.api.model.VolumeMountBuilder;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.apps.DeploymentBuilder;
import io.fabric8.kubernetes.api.model.apps.DeploymentStrategy;
import io.fabric8.kubernetes.api.model.apps.DeploymentStrategyBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Volumes of the containers (docs/adr/0022): every container of a workload mounts them. */
public final class WorkloadVolumes {

    public static final String MOUNT_PATH_MESSAGE = "Chemin de montage invalide : chemin absolu, sans « : » ni « .. » "
            + "(ex. /data).";

    private static final Pattern MOUNT_PATH = Pattern.compile("^(/[^/:\\p{Cntrl}]+)+$");

    private WorkloadVolumes() {
    }

    public static boolean validMountPath(String path) {
        return path != null && path.length() <= 512 && MOUNT_PATH.matcher(path).matches()
                && !List.of(path.split("/")).contains("..");
    }

    public static String defaultMountPath(String volume) {
        return "/mnt/" + volume;
    }

    public static AttachmentView attach(KubernetesClient kube, String ns, String name, PersistentVolumeClaim pvc,
            String mountPath) {
        Workloads.Found found = Workloads.require(kube, ns, name);
        String claim = pvc.getMetadata().getName();
        boolean taken = found.spec().getContainers().stream().map(Container::getVolumeMounts)
                .anyMatch(mounts -> mounts != null && mounts.stream().anyMatch(m -> mountPath.equals(m.getMountPath())));
        if (taken) {
            throw ApiException.invalid("mountPath", "Un volume est déjà monté sur " + mountPath + ".");
        }
        return apply(kube, ns, found, claim, spec -> mount(spec, pvc, mountPath), "Le volume est monté sur " + mountPath + ".");
    }

    public static AttachmentView detach(KubernetesClient kube, String ns, String name, String claim) {
        Workloads.Found found = Workloads.require(kube, ns, name);
        boolean attached = found.spec().getVolumes() != null && found.spec().getVolumes().stream()
                .anyMatch(v -> uses(v, claim));
        if (!attached) {
            throw VolumesResource.notAttached(claim);
        }
        return apply(kube, ns, found, claim, spec -> unmount(spec, claim), "Le volume est détaché.");
    }

    private interface Change {
        void on(PodSpec spec);
    }

    private static AttachmentView apply(KubernetesClient kube, String ns, Workloads.Found found, String claim,
            Change change, String done) {
        if (found.deployment() != null) {
            String name = found.deployment().getMetadata().getName();
            kube.apps().deployments().inNamespace(ns).withName(name).edit(d -> {
                Deployment edited = new DeploymentBuilder(d).build();
                change.on(edited.getSpec().getTemplate().getSpec());
                edited.getSpec().setStrategy(strategy(edited.getSpec().getTemplate().getSpec()));
                return edited;
            });
            return new AttachmentView(claim, new Consumer(Volumes.WORKLOAD, name), Effect.ROLLOUT,
                    done + " Les pods du déploiement sont remplacés, avec une courte interruption.");
        }
        PodSpec spec = new PodSpecBuilder(found.pod().getSpec()).build();
        change.on(spec);
        Workloads.recreate(kube, ns, found.pod(), spec);
        return new AttachmentView(claim, new Consumer(Volumes.WORKLOAD, found.pod().getMetadata().getName()),
                Effect.RECREATED, done + " Les volumes d'un pod seul ne sont pas modifiables : le pod a été supprimé "
                        + "puis recréé, ce qui n'était pas dans un volume est perdu.");
    }

    /**
     * Recreate with a volume: a rolling update would run the old and the new pod on the same files.
     * Otherwise one extra pod at a time, which the quota pre-flight counts.
     */
    static DeploymentStrategy strategy(PodSpec spec) {
        boolean volume = spec.getVolumes() != null
                && spec.getVolumes().stream().anyMatch(v -> v.getPersistentVolumeClaim() != null);
        return volume ? new DeploymentStrategyBuilder().withType("Recreate").build()
                : new DeploymentStrategyBuilder().withType("RollingUpdate").withNewRollingUpdate()
                        .withNewMaxSurge(1).withNewMaxUnavailable(0).endRollingUpdate().build();
    }

    static void mount(PodSpec spec, PersistentVolumeClaim pvc, String mountPath) {
        String claim = pvc.getMetadata().getName();
        String name = Volumes.POD_VOLUME_PREFIX + claim;
        List<Volume> volumes = new ArrayList<>(spec.getVolumes() == null ? List.of() : spec.getVolumes());
        volumes.add(new VolumeBuilder().withName(name).withNewPersistentVolumeClaim().withClaimName(claim)
                .endPersistentVolumeClaim().build());
        spec.setVolumes(volumes);
        VolumeMount mount = new VolumeMountBuilder().withName(name).withMountPath(mountPath)
                .withSubPath(Volumes.prepared(pvc) ? Volumes.CONTAINER_SUB_PATH : null).build();
        for (Container c : spec.getContainers()) {
            List<VolumeMount> mounts = new ArrayList<>(c.getVolumeMounts() == null ? List.of() : c.getVolumeMounts());
            mounts.add(mount);
            c.setVolumeMounts(mounts);
        }
    }

    static void unmount(PodSpec spec, String claim) {
        Set<String> names = spec.getVolumes().stream().filter(v -> uses(v, claim)).map(Volume::getName)
                .collect(Collectors.toSet());
        spec.setVolumes(spec.getVolumes().stream().filter(v -> !uses(v, claim)).toList());
        List<Container> containers = new ArrayList<>(spec.getContainers());
        containers.addAll(spec.getInitContainers() == null ? List.of() : spec.getInitContainers());
        for (Container c : containers) {
            if (c.getVolumeMounts() != null) {
                c.setVolumeMounts(c.getVolumeMounts().stream().filter(m -> !names.contains(m.getName())).toList());
            }
        }
    }

    private static boolean uses(Volume volume, String claim) {
        return volume.getPersistentVolumeClaim() != null && claim.equals(volume.getPersistentVolumeClaim().getClaimName());
    }
}
