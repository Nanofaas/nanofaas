package it.unimib.datai.nanofaas.modules.k8sdeploymentprovider.cli;

import picocli.CommandLine;

/** Explicit CLI no-op for a module with no CLI surface. */
public final class CliNoop {
    private CliNoop() {}

    public static void register(CommandLine root) {}
}
