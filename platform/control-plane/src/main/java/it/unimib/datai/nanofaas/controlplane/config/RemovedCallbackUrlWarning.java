package it.unimib.datai.nanofaas.controlplane.config;

import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/** Warns at startup about callback URL keys that providers no longer read: warm functions answer over HTTP. */
@Component
public class RemovedCallbackUrlWarning {

    private static final Logger log = LoggerFactory.getLogger(RemovedCallbackUrlWarning.class);
    private static final List<String> KEYS = List.of(
            "nanofaas.k8s.callback-url", "nanofaas.containerd.callback-url", "nanofaas.container-local.callback-url");

    RemovedCallbackUrlWarning(Environment environment) {
        for (String key : setKeys(environment)) {
            log.warn("{} is set but no longer has an effect: warm functions answer over HTTP; remove it", key);
        }
    }

    /** The removed keys set in any relaxed spelling (callbackUrl, NANOFAAS_K8S_CALLBACKURL, ...). */
    static List<String> setKeys(Environment environment) {
        Binder binder = Binder.get(environment);
        return KEYS.stream().filter(key -> binder.bind(key, String.class).isBound()).toList();
    }
}
