package fr.polytech.polyopenstack.api;

import static org.junit.jupiter.api.Assertions.assertTrue;

import fr.polytech.polyopenstack.api.audit.Audit;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.kubernetes.client.WithKubernetesTestServer;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.PATCH;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import org.jboss.jandex.AnnotationTarget;
import org.jboss.jandex.DotName;
import org.jboss.jandex.Index;
import org.jboss.jandex.Indexer;
import org.junit.jupiter.api.Test;

/** Every write endpoint names its audit action (spec 11.1, issue #33). */
@QuarkusTest
@WithKubernetesTestServer
class AuditCoverageTest {

    @Test
    void everyWriteEndpointIsAudited() throws Exception {
        List<String> missing = new ArrayList<>();
        for (Class<?> resource : resources()) {
            for (Method m : resource.getDeclaredMethods()) {
                boolean write = m.isAnnotationPresent(POST.class) || m.isAnnotationPresent(PUT.class)
                        || m.isAnnotationPresent(PATCH.class) || m.isAnnotationPresent(DELETE.class);
                if (write && !m.isAnnotationPresent(Audit.class)) {
                    missing.add(resource.getSimpleName() + "." + m.getName());
                }
            }
        }
        assertTrue(missing.isEmpty(), "Write endpoints without @Audit: " + missing);
    }

    /** Resource classes of the API module, found by scanning its compiled classes. */
    static List<Class<?>> resources() throws Exception {
        Indexer indexer = new Indexer();
        java.nio.file.Path root = java.nio.file.Path.of(ApiConfig.class.getProtectionDomain().getCodeSource()
                .getLocation().toURI());
        try (var files = java.nio.file.Files.walk(root)) {
            for (java.nio.file.Path f : files.filter(p -> p.toString().endsWith(".class")).toList()) {
                try (var in = java.nio.file.Files.newInputStream(f)) {
                    indexer.index(in);
                }
            }
        }
        Index index = indexer.complete();
        List<Class<?>> classes = new ArrayList<>();
        index.getAnnotations(DotName.createSimple(Path.class)).stream()
                .filter(a -> a.target().kind() == AnnotationTarget.Kind.CLASS)
                .forEach(a -> {
                    try {
                        classes.add(Class.forName(a.target().asClass().name().toString()));
                    } catch (ClassNotFoundException e) {
                        throw new IllegalStateException(e);
                    }
                });
        assertTrue(classes.size() >= 5, "resources found: " + classes);
        return classes;
    }
}
