package it.unimib.datai.nanofaas.modules.p2pdiscovery.wire;

import io.scalecube.cluster.transport.api.MessageCodec;

/** Factory for the bounded codec used by the ScaleCube transport. */
public final class ScaleCubeWireCodec {
    private ScaleCubeWireCodec() {
    }

    public static MessageCodec create() {
        return new PeerClusterCodec();
    }
}
