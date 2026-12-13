package it.unimib.datai.nanofaas.buildmetadataapi;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class BuildMetadataTest {

    @Test
    void unavailableBuildAndRuntimeFieldsAreRepresentedAsNull() {
        BuildMetadata metadata = new BuildMetadata(
                null,
                "revision-123",
                null,
                List.of("build-metadata"),
                null,
                null);

        assertNull(metadata.version());
        assertNull(metadata.dirty());
        assertNull(metadata.build());
        assertNull(metadata.runtime());
        assertEquals(List.of("build-metadata"), metadata.modules());
    }
}
