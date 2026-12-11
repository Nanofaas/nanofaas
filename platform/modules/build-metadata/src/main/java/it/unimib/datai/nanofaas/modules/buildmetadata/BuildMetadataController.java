package it.unimib.datai.nanofaas.modules.buildmetadata;

import it.unimib.datai.nanofaas.buildmetadataapi.BuildMetadata;
import it.unimib.datai.nanofaas.buildmetadataapi.BuildMetadataSource;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class BuildMetadataController {

    private final BuildMetadataSource buildMetadataProvider;

    BuildMetadataController(BuildMetadataSource buildMetadataProvider) {
        this.buildMetadataProvider = buildMetadataProvider;
    }

    @GetMapping("/modules/build-metadata")
    BuildMetadata describe() {
        return buildMetadataProvider.get();
    }
}
