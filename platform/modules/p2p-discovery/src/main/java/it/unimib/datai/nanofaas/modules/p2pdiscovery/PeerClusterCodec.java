package it.unimib.datai.nanofaas.modules.p2pdiscovery;

import io.scalecube.cluster.transport.api.Message;
import io.scalecube.cluster.transport.api.MessageCodec;
import it.unimib.datai.nanofaas.modules.p2pdiscovery.wire.ScaleCubeWireCodec;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/** Adapts the product's transport and compatibility probes to its wire codec. */
final class PeerClusterCodec implements MessageCodec {
    private final MessageCodec delegate = ScaleCubeWireCodec.create();

    @Override
    public Message deserialize(InputStream in) throws IOException, ClassNotFoundException {
        try {
            return delegate.deserialize(in);
        } catch (IOException | ClassNotFoundException | RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException(e);
        }
    }

    @Override
    public void serialize(Message message, OutputStream out) throws IOException {
        try {
            delegate.serialize(message, out);
        } catch (IOException | RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException(e);
        }
    }
}
