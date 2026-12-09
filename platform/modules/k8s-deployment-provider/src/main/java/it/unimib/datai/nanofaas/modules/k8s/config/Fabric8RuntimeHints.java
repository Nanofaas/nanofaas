package it.unimib.datai.nanofaas.modules.k8s.config;

import io.fabric8.kubernetes.api.model.DeleteOptions;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.client.impl.KubernetesClientImpl;
import org.springframework.aot.hint.MemberCategory;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.RuntimeHintsRegistrar;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.ImportRuntimeHints;

import java.io.IOException;
import java.net.JarURLConnection;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.jar.JarFile;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;

/**
 * Registers the fabric8 types the native image reaches only reflectively.
 * <p>
 * Spring Boot AOT processing overwrites static {@code reflect-config.json} files
 * placed in {@code META-INF/native-image/}, so we use {@link RuntimeHintsRegistrar}
 * which gets properly merged with the AOT-generated configuration.
 */
@Configuration
@ImportRuntimeHints(Fabric8RuntimeHints.Fabric8Hints.class)
@SuppressWarnings("java:S1118") // @Configuration class: Spring must be able to instantiate it
public class Fabric8RuntimeHints {

    private static final List<String> FABRIC8_MODEL_PACKAGES = List.of(
            "io.fabric8.kubernetes.api.model",
            "io.fabric8.kubernetes.api.model.apps",
            "io.fabric8.kubernetes.api.model.autoscaling.v2"
    );

    static class Fabric8Hints implements RuntimeHintsRegistrar {
        @Override
        public void registerHints(RuntimeHints hints, ClassLoader classLoader) {
            // Fabric8 serializes Pod reflectively when creating validation pods.
            hints.reflection().registerType(Pod.class, MemberCategory.INVOKE_PUBLIC_METHODS);
            // Fabric8 serializes DeleteOptions reflectively when deleting validation pods.
            hints.reflection().registerType(DeleteOptions.class, MemberCategory.INVOKE_PUBLIC_METHODS);
            // Fabric8's KubernetesClientBuilder locates this class dynamically; keep it reachable in native images.
            hints.reflection().registerType(
                    KubernetesClientImpl.class,
                    MemberCategory.INVOKE_DECLARED_CONSTRUCTORS,
                    MemberCategory.INVOKE_PUBLIC_CONSTRUCTORS
            );
            // OidcTokenProvider deserializes a token response (#306, #307).
            hints.reflection().registerType(io.fabric8.kubernetes.client.utils.OpenIDConnectionUtils.OAuthToken.class,
                    MemberCategory.INVOKE_PUBLIC_CONSTRUCTORS, MemberCategory.INVOKE_DECLARED_CONSTRUCTORS,
                    MemberCategory.ACCESS_DECLARED_FIELDS, MemberCategory.INVOKE_PUBLIC_METHODS);
            // ExecCommandPath deserializes an exec plugin's ExecCredential (#351).
            for (Class<?> type : new Class<?>[]{io.fabric8.kubernetes.client.Config.ExecCredential.class,
                    io.fabric8.kubernetes.client.Config.ExecCredentialSpec.class,
                    io.fabric8.kubernetes.client.Config.ExecCredentialStatus.class}) {
                hints.reflection().registerType(type, MemberCategory.INVOKE_PUBLIC_CONSTRUCTORS,
                        MemberCategory.ACCESS_PUBLIC_FIELDS);
            }
            registerFabric8ModelHints(hints, classLoader);
        }

        private static void registerFabric8ModelHints(RuntimeHints hints, ClassLoader classLoader) {
            for (String pkg : FABRIC8_MODEL_PACKAGES) {
                for (String className : findClassesInPackage(classLoader, pkg)) {
                    if (!isBuilderOrFluent(className)) {
                        registerTypeHint(hints, classLoader, className);
                    }
                }
            }
        }

        /**
         * Jackson reads and writes the model classes, never the builders and fluents generated beside
         * each of them (PodBuilder, PodFluent and its Nested classes): three quarters of the model
         * packages' classes, and most of their public methods.
         */
        static boolean isBuilderOrFluent(String className) {
            String outer = className.substring(className.lastIndexOf('.') + 1).split("\\$", 2)[0];
            return outer.endsWith("Builder") || outer.endsWith("Fluent");
        }

        private static Set<String> findClassesInPackage(ClassLoader classLoader, String packageName) {
            String packagePath = packageName.replace('.', '/');
            Set<String> classNames = new LinkedHashSet<>();
            try {
                Enumeration<URL> resources = classLoader.getResources(packagePath);
                while (resources.hasMoreElements()) {
                    URL url = resources.nextElement();
                    if ("jar".equals(url.getProtocol())) {
                        collectFromJar(url, packagePath, classNames);
                    } else if ("file".equals(url.getProtocol())) {
                        collectFromDirectory(url, packagePath, classNames);
                    }
                }
            } catch (IOException _) {
                // Best effort: explicit hints above still cover known hotspots.
            }
            return classNames;
        }

        private static void collectFromJar(URL url, String packagePath, Set<String> out) {
            try {
                JarURLConnection conn = (JarURLConnection) url.openConnection();
                try (JarFile jarFile = conn.getJarFile()) {
                    jarFile.stream()
                            .map(ZipEntry::getName)
                            .filter(name -> name.startsWith(packagePath + "/"))
                            .filter(name -> name.endsWith(".class"))
                            .filter(name -> !name.endsWith("package-info.class"))
                            .filter(name -> !name.endsWith("module-info.class"))
                            .map(name -> name.substring(0, name.length() - 6).replace('/', '.'))
                            .forEach(out::add);
                }
            } catch (IOException _) {
                // Ignore and continue.
            }
        }

        private static void collectFromDirectory(URL url, String packagePath, Set<String> out) {
            try {
                Path packageDir = Paths.get(url.toURI());
                try (Stream<Path> files = Files.walk(packageDir)) {
                    files.filter(Files::isRegularFile)
                            .map(path -> packageDir.relativize(path).toString())
                            .filter(name -> name.endsWith(".class"))
                            .filter(name -> !name.endsWith("package-info.class"))
                            .filter(name -> !name.endsWith("module-info.class"))
                            .map(name -> packagePath + "/" + name.replace('\\', '/'))
                            .map(name -> name.substring(0, name.length() - 6).replace('/', '.'))
                            .forEach(out::add);
                }
            } catch (IOException | URISyntaxException _) {
                // Ignore and continue.
            }
        }

        private static void registerTypeHint(RuntimeHints hints, ClassLoader classLoader, String className) {
            try {
                Class<?> type = Class.forName(className, false, classLoader);
                if (type.isInterface() || type.isAnnotation()) {
                    return;
                }
                hints.reflection().registerType(
                        type,
                        MemberCategory.INVOKE_DECLARED_CONSTRUCTORS,
                        MemberCategory.INVOKE_PUBLIC_CONSTRUCTORS,
                        MemberCategory.INVOKE_PUBLIC_METHODS
                );
            } catch (ClassNotFoundException | LinkageError _) {
                // Ignore problematic classes and keep best-effort registration.
            }
        }
    }
}
