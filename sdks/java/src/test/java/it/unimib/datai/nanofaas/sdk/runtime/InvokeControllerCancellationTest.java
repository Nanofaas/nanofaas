package it.unimib.datai.nanofaas.sdk.runtime;

import it.unimib.datai.nanofaas.common.model.InvocationRequest;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class InvokeControllerCancellationTest {
    @Test
    void interruptedInvocationHasNoWireSuccess() throws Exception {
        HandlerRegistry handlers = mock(HandlerRegistry.class);
        when(handlers.resolve()).thenReturn(_ -> "unused");
        InvocationRuntimeContextResolver contexts = mock(InvocationRuntimeContextResolver.class);
        when(contexts.resolve(any(), any())).thenReturn(new InvocationRuntimeContext("execution", "trace"));
        HandlerExecutor executor = mock(HandlerExecutor.class);
        when(executor.execute(any(), any())).thenThrow(new InterruptedException("cancelled"));
        InvokeController controller = new InvokeController(handlers, contexts, mock(ColdStartTracker.class), executor);

        var request = new InvocationRequest(null, null);
        assertThrows(InvocationCancelledException.class, () ->
                controller.invoke(request, "execution", "trace", "1"));
        Thread.interrupted();
    }
}
