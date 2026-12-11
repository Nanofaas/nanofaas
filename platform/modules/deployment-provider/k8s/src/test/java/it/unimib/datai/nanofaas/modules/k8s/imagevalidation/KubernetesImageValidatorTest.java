package it.unimib.datai.nanofaas.modules.k8s.imagevalidation;

import io.fabric8.kubernetes.api.model.ContainerStateBuilder;
import io.fabric8.kubernetes.api.model.ContainerStatusBuilder;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.api.model.PodList;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.MixedOperation;
import io.fabric8.kubernetes.client.dsl.PodResource;
import it.unimib.datai.nanofaas.common.model.ExecutionMode;
import it.unimib.datai.nanofaas.common.model.FunctionSpec;
import it.unimib.datai.nanofaas.modules.k8s.config.KubernetesProperties;
import it.unimib.datai.nanofaas.deploymentproviderapi.ImageValidationException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class KubernetesImageValidatorTest {

    @Test
    void validate_deployment_usesCreateInsteadOfCreateOrReplace() {
        K8sMocks mocks = mockK8s(runningPod(), null);

        KubernetesImageValidator validator = new KubernetesImageValidator(
                mocks.provider,
                new KubernetesProperties("nanofaas", null)
        );

        validator.validate(deploymentSpec("word-stats-java", "ghcr.io/miciav/nanofaas/java-word-stats:v0.11.4-arm64", null));

        verify(mocks.podResource).create();
        verify(mocks.podResource, never()).createOrReplace();
    }

    @Test
    void validate_deployment_createsAndDeletesValidationPodInNativeRuntime() {
        K8sMocks mocks = mockK8s(runningPod(), null);

        KubernetesImageValidator validator = new KubernetesImageValidator(
                mocks.provider,
                new KubernetesProperties("nanofaas", null)
        );

        String previous = System.getProperty("org.graalvm.nativeimage.imagecode");
        System.setProperty("org.graalvm.nativeimage.imagecode", "runtime");
        try {
            validator.validate(new FunctionSpec(
                    "word-stats-java",
                    "ghcr.io/miciav/nanofaas/java-word-stats:v0.11.4-arm64",
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    ExecutionMode.DEPLOYMENT,
                    null,
                    null,
                    null
            ));
        } finally {
            if (previous == null) {
                System.clearProperty("org.graalvm.nativeimage.imagecode");
            } else {
                System.setProperty("org.graalvm.nativeimage.imagecode", previous);
            }
        }

        verify(mocks.podResource).create();
        verify(mocks.namedPod).delete();
    }

    @Test
    void validate_nonDeployment_skipsValidation() {
        @SuppressWarnings("unchecked")
        ObjectProvider<KubernetesClient> provider = mock(ObjectProvider.class);

        KubernetesImageValidator validator = new KubernetesImageValidator(
                provider,
                new KubernetesProperties("nanofaas", null)
        );

        FunctionSpec localSpec = new FunctionSpec(
                "echo",
                "ghcr.io/example/echo:v1",
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                ExecutionMode.LOCAL,
                null,
                null,
                null
        );

        validator.validate(localSpec);

        verifyNoInteractions(provider);
    }

    @Test
    void validate_whenClientProviderFails_throwsRegistryUnavailable() {
        @SuppressWarnings("unchecked")
        ObjectProvider<KubernetesClient> provider = mock(ObjectProvider.class);
        when(provider.getObject()).thenThrow(new RuntimeException("k8s unavailable"));

        KubernetesImageValidator validator = new KubernetesImageValidator(
                provider,
                new KubernetesProperties("nanofaas", null)
        );

        FunctionSpec spec = deploymentSpec("fn", "ghcr.io/example/fn:v1", null);
        assertThatThrownBy(() -> validator.validate(spec))
                .isInstanceOf(ImageValidationException.class)
                .extracting(ex -> ((ImageValidationException) ex).errorCode())
                .isEqualTo("IMAGE_REGISTRY_UNAVAILABLE");
    }

    @Test
    void validate_whenImageNotFound_mapsToImageNotFoundError() {
        Pod pullError = waitingPod("ErrImagePull", "manifest unknown");
        K8sMocks mocks = mockK8s(pullError, null);

        KubernetesImageValidator validator = new KubernetesImageValidator(
                mocks.provider,
                new KubernetesProperties("nanofaas", null)
        );

        FunctionSpec spec = deploymentSpec("fn", "ghcr.io/example/missing:v1", null);
        assertThatThrownBy(() -> validator.validate(spec))
                .isInstanceOf(ImageValidationException.class)
                .extracting(ex -> ((ImageValidationException) ex).errorCode())
                .isEqualTo("IMAGE_NOT_FOUND");
    }

    @Test
    void validate_whenAuthError_mapsToAuthRequired() {
        Pod pullError = waitingPod("ImagePullBackOff", "pull access denied for ghcr.io/private/fn");
        K8sMocks mocks = mockK8s(pullError, null);

        KubernetesImageValidator validator = new KubernetesImageValidator(
                mocks.provider,
                new KubernetesProperties("nanofaas", null)
        );

        FunctionSpec spec = deploymentSpec("fn", "ghcr.io/private/fn:v1", null);
        assertThatThrownBy(() -> validator.validate(spec))
                .isInstanceOf(ImageValidationException.class)
                .extracting(ex -> ((ImageValidationException) ex).errorCode())
                .isEqualTo("IMAGE_PULL_AUTH_REQUIRED");
    }

    @Test
    void validate_whenInvalidImageNameReason_mapsToNotFound() {
        Pod pullError = waitingPod("InvalidImageName", "invalid image reference");
        K8sMocks mocks = mockK8s(pullError, null);

        KubernetesImageValidator validator = new KubernetesImageValidator(
                mocks.provider,
                new KubernetesProperties("nanofaas", null)
        );

        FunctionSpec spec = deploymentSpec("fn", "not_a_valid_ref", null);
        assertThatThrownBy(() -> validator.validate(spec))
                .isInstanceOf(ImageValidationException.class)
                .extracting(ex -> ((ImageValidationException) ex).errorCode())
                .isEqualTo("IMAGE_NOT_FOUND");
    }

    @Test
    void validate_usesClientNamespaceWhenPropertyIsBlank() {
        K8sMocks mocks = mockK8s(runningPod(), "team-a");

        KubernetesImageValidator validator = new KubernetesImageValidator(
                mocks.provider,
                new KubernetesProperties("  ", null)
        );

        validator.validate(deploymentSpec("fn", "ghcr.io/example/fn:v1", null));

        verify(mocks.pods, atLeastOnce()).inNamespace("team-a");
    }

    @Test
    void validate_usesDefaultNamespaceWhenNoNamespaceAvailable() {
        K8sMocks mocks = mockK8s(runningPod(), null);

        KubernetesImageValidator validator = new KubernetesImageValidator(
                mocks.provider,
                new KubernetesProperties(null, null)
        );

        validator.validate(deploymentSpec("fn", "ghcr.io/example/fn:v1", null));

        verify(mocks.pods, atLeastOnce()).inNamespace("default");
    }

    /** The validation pod pulls like the function Deployment will: images loaded into the node pass under IfNotPresent. */
    @Test
    void validate_pullsWithTheConfiguredImagePullPolicy() {
        K8sMocks mocks = mockK8s(runningPod(), null);

        KubernetesImageValidator validator = new KubernetesImageValidator(
                mocks.provider,
                new KubernetesProperties("nanofaas", null, "IfNotPresent")
        );

        validator.validate(deploymentSpec("fn", "nanofaas/local:dev", null));

        var captor = org.mockito.ArgumentCaptor.forClass(Pod.class);
        verify(mocks.pods).resource(captor.capture());
        assertThat(captor.getValue().getSpec().getContainers().getFirst().getImagePullPolicy()).isEqualTo("IfNotPresent");
    }

    /** Under pullPolicy Never an absent image never becomes pullable: it is reported at once, not after the timeout. */
    @Test
    void validate_whenImageIsAbsentUnderNeverPolicy_mapsToNotFound() {
        Pod neverPull = waitingPod("ErrImageNeverPull",
                "Container image \"nanofaas/missing:dev\" is not present with pull policy of Never");
        K8sMocks mocks = mockK8s(neverPull, null);

        KubernetesImageValidator validator = new KubernetesImageValidator(
                mocks.provider,
                new KubernetesProperties("nanofaas", null, "Never"),
                java.time.Duration.ofMillis(300),
                java.time.Duration.ofMillis(10)
        );

        assertThatThrownBy(() -> validator.validate(deploymentSpec("fn", "nanofaas/missing:dev", null)))
                .isInstanceOf(ImageValidationException.class)
                .extracting(ex -> ((ImageValidationException) ex).errorCode())
                .isEqualTo("IMAGE_NOT_FOUND");
    }

    @Test
    void validate_trimsAndFiltersImagePullSecrets() {
        K8sMocks mocks = mockK8s(runningPod(), null);

        KubernetesImageValidator validator = new KubernetesImageValidator(
                mocks.provider,
                new KubernetesProperties("nanofaas", null)
        );

        validator.validate(deploymentSpec(
                "fn",
                "ghcr.io/example/fn:v1",
                List.of("  regcred-a  ", "", "  ", "regcred-b")
        ));

        @SuppressWarnings("unchecked")
        var captor = org.mockito.ArgumentCaptor.forClass(Pod.class);
        verify(mocks.pods).resource(captor.capture());
        Pod created = captor.getValue();
        assertThat(created.getSpec().getImagePullSecrets())
                .extracting(ref -> ref.getName())
                .containsExactly("regcred-a", "regcred-b");
    }

    @SuppressWarnings("unchecked")
    /** #319: a create the API rejected leaves the same-named Pod, which this validation never owned, alone. */
    @Test
    void validate_rejectedCreateDeletesNothing() {
        K8sMocks mocks = mockK8s(runningPod(), null);
        when(mocks.podResource.create()).thenThrow(new io.fabric8.kubernetes.client.KubernetesClientException(
                "pods already exists", 409, null));
        KubernetesImageValidator validator = new KubernetesImageValidator(mocks.provider, new KubernetesProperties("nanofaas", null));

        assertThatThrownBy(() -> validator.validate(deploymentSpec("fn", "ghcr.io/example/fn:v1", null)));

        verify(mocks.namedPod, never()).delete();
    }

    /** #319: cleanup removes the Pod the API created, identified by its UID, not a replacement with the same name. */
    @Test
    void validate_cleanupSparesAReplacementWithTheSameName() {
        Pod replacement = runningPod();
        replacement.getMetadata().setUid("someone-else");
        K8sMocks mocks = mockK8s(replacement, null);
        KubernetesImageValidator validator = new KubernetesImageValidator(mocks.provider, new KubernetesProperties("nanofaas", null));

        validator.validate(deploymentSpec("fn", "ghcr.io/example/fn:v1", null));

        verify(mocks.namedPod, never()).delete();
    }

    private K8sMocks mockK8s(Pod observedPod, String clientNamespace) {
        ObjectProvider<KubernetesClient> provider = mock(ObjectProvider.class);
        KubernetesClient client = mock(KubernetesClient.class);
        MixedOperation<Pod, PodList, PodResource> pods = mock(MixedOperation.class);
        PodResource podResource = mock(PodResource.class);
        PodResource namedPod = mock(PodResource.class);

        when(provider.getObject()).thenReturn(client);
        when(client.pods()).thenReturn(pods);
        when(client.getNamespace()).thenReturn(clientNamespace);
        when(pods.inNamespace(anyString())).thenReturn(pods);
        when(pods.resource(any(Pod.class))).thenReturn(podResource);
        when(pods.withName(anyString())).thenReturn(namedPod);
        when(namedPod.get()).thenReturn(observedPod);
        // The API answers a create with the object it stored, UID included.
        when(podResource.create()).thenReturn(new PodBuilder().withNewMetadata().withUid("validation-uid").endMetadata().build());

        return new K8sMocks(provider, client, pods, podResource, namedPod);
    }

    private Pod runningPod() {
        return new PodBuilder()
                .withNewMetadata().withUid("validation-uid").endMetadata()
                .withNewStatus()
                .withPhase("Running")
                .endStatus()
                .build();
    }

    private Pod waitingPod(String reason, String message) {
        return new PodBuilder()
                .withNewMetadata().withUid("validation-uid").endMetadata()
                .withNewStatus()
                .withPhase("Pending")
                .withContainerStatuses(new ContainerStatusBuilder()
                        .withState(new ContainerStateBuilder()
                                .withNewWaiting()
                                .withReason(reason)
                                .withMessage(message)
                                .endWaiting()
                                .build())
                        .build())
                .endStatus()
                .build();
    }

    private FunctionSpec deploymentSpec(String name, String image, List<String> imagePullSecrets) {
        return new FunctionSpec(
                name,
                image,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                ExecutionMode.DEPLOYMENT,
                null,
                null,
                null,
                imagePullSecrets
        );
    }

    private record K8sMocks(
            ObjectProvider<KubernetesClient> provider,
            KubernetesClient client,
            MixedOperation<Pod, PodList, PodResource> pods,
            PodResource podResource,
            PodResource namedPod
    ) { }
}
