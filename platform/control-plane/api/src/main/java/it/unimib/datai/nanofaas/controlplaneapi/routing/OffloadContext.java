package it.unimib.datai.nanofaas.controlplaneapi.routing;
/** Trusted raw HTTP metadata. Any hop-marker presence prevents a second forwarding hop. */
public record OffloadContext(boolean offloadedHop,String traceparent,String tracestate,Metadata metadata,boolean invalidMetadata) {
    public record Metadata(String origin,String originIncarnation,long epoch,String assignment) {}
    public OffloadContext(boolean hop,String parent,String state) { this(hop,parent,state,null,false); }
    private static final OffloadContext NONE=new OffloadContext(false,null,null);
    public static OffloadContext none() { return NONE; }
}
