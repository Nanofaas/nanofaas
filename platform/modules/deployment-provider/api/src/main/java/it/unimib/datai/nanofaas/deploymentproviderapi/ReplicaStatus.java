package it.unimib.datai.nanofaas.deploymentproviderapi;

public record ReplicaStatus(int desiredReplicas, int readyReplicas) {
    public ReplicaStatus {
        if (desiredReplicas < 0 || readyReplicas < 0) {
            throw new IllegalArgumentException("replica counts must be non-negative");
        }
    }
}
