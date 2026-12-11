package it.unimib.datai.nanofaas.buildmetadataapi;

/** Exposes the control-plane artifact's build and runtime identity. */
public interface BuildMetadataSource {
    BuildMetadata get();
}
