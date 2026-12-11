package it.unimib.datai.nanofaas.modules.offload.oneshot.api;
import java.util.*;
/**
 * Compare-and-set configuration; readers keep immutable snapshots through an auction. P2P and forecasting are
 * guaranteed at startup ({@code OffloadConfiguration.oneShotRequirements}), so any settings may be stored.
 */
public final class OneShotConfigurationStore {
    public record Snapshot(long revision,OneShotSettings settings) {}
    public static final class RevisionConflict extends IllegalStateException {}
    private Snapshot current;
    public synchronized Optional<Snapshot> snapshot() { return Optional.ofNullable(current); }
    public synchronized Snapshot replace(long expected,OneShotSettings settings) {
        if(expected!=(current==null?0:current.revision())) throw new RevisionConflict();
        current=new Snapshot(expected+1,Objects.requireNonNull(settings));return current;
    }
}
