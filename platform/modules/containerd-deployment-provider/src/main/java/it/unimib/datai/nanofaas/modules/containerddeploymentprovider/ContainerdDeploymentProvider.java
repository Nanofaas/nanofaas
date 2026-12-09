package it.unimib.datai.nanofaas.modules.containerddeploymentprovider;

import it.unimib.datai.nanofaas.containerdeployment.ContainerRuntimeAdapter;
import it.unimib.datai.nanofaas.containerdeployment.EndpointProbe;
import it.unimib.datai.nanofaas.containerdeployment.LocalDeploymentSettings;
import it.unimib.datai.nanofaas.containerdeployment.LocalManagedDeploymentProvider;
import it.unimib.datai.nanofaas.containerdeployment.ManagedReplicaPoolFactory;
import it.unimib.datai.nanofaas.controlplane.deployment.ProvisionResult;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;

public final class ContainerdDeploymentProvider extends LocalManagedDeploymentProvider {
    private final String namespace;
    private final String unrecordedCatalogNamespace;

    public ContainerdDeploymentProvider(ContainerRuntimeAdapter adapter, ContainerdProperties properties,
                                        EndpointProbe endpointProbe, ManagedReplicaPoolFactory proxyFactory) {
        super("containerd", new LocalDeploymentSettings(properties.callbackUrl(),
                properties.readinessTimeout(), properties.readinessPollInterval()),
                adapter, endpointProbe, proxyFactory);
        this.namespace = properties.namespace();
        this.unrecordedCatalogNamespace = properties.unrecordedCatalogNamespace();
    }

    /**
     * The name prefix does not carry the containerd namespace, and the adapter queries only the
     * configured one, so the namespace is recorded with the deployment (#317).
     */
    @Override
    protected Map<String, String> identityObjects() {
        return Map.of(ProvisionResult.NAMESPACE, namespace);
    }

    @Override
    protected void verifyIdentity(String functionName, Map<String, String> deploymentObjects) {
        String recorded = deploymentObjects.get(ProvisionResult.NAMESPACE);
        if (recorded == null) {
            // A record from before namespaces were recorded: its origin is the configured assumption.
            if (!namespace.equals(unrecordedCatalogNamespace)) {
                throw new IllegalArgumentException("Function '" + functionName + "' was recorded without its"
                        + " containerd namespace and is attributed to '" + unrecordedCatalogNamespace
                        + "', not the configured '" + namespace + "'; set"
                        + " NANOFAAS_CONTAINERD_UNRECORDEDCATALOGNAMESPACE to the namespace it was created in");
            }
        } else if (!recorded.equals(namespace)) {
            throw new IllegalArgumentException("Function '" + functionName + "' was deployed in containerd namespace '"
                    + recorded + "', but this control plane uses '" + namespace
                    + "'; configure that namespace to recover or remove it");
        }
    }

    @Override
    protected String containerNamePrefix(String functionName) {
        return namePrefix(functionName);
    }

    static String namePrefix(String functionName) {
        if (functionName == null || functionName.isBlank()) {
            throw new IllegalArgumentException("function name is required for containerd deployment");
        }
        String slug = trimDashes(functionName.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-"));
        if (slug.isEmpty()) slug = "fn";
        if (slug.length() > 44) slug = trimDashes(slug.substring(0, 44));
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(functionName.getBytes(StandardCharsets.UTF_8));
            return "nanofaas-" + slug + "-" + HexFormat.of().formatHex(digest, 0, 5);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }

    private static String trimDashes(String value) {
        int start = 0;
        int end = value.length();
        while (start < end && value.charAt(start) == '-') start++;
        while (end > start && value.charAt(end - 1) == '-') end--;
        return value.substring(start, end);
    }

    @Override
    protected String containerName(String functionName, int replicaIndex) {
        if (replicaIndex < 1) throw new IllegalArgumentException("replica index must be positive");
        return containerNamePrefix(functionName) + "-r" + replicaIndex;
    }
}
