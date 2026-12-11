package it.unimib.datai.nanofaas.controlplane.service;

import it.unimib.datai.nanofaas.executionruntimeapi.InvocationKind;
import it.unimib.datai.nanofaas.executionruntimeapi.InvocationTask;
import it.unimib.datai.nanofaas.controlplane.capacity.FunctionCapacityRegistry;
import it.unimib.datai.nanofaas.controlplane.dispatch.DispatchFixtures;
import it.unimib.datai.nanofaas.controlplane.execution.ExecutionFixtures;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import it.unimib.datai.nanofaas.common.model.*;
import it.unimib.datai.nanofaas.controlplane.dispatch.*;
import it.unimib.datai.nanofaas.controlplane.execution.*;
import okhttp3.mockwebserver.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.reactive.function.client.WebClient;
import java.util.*;
import java.util.concurrent.*;
import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;

/**
 * A warm marked response concludes from HTTP alone. A callback from an older image carries a different
 * output, so the test shows that whichever completion arrives first is the answer and the second changes nothing.
 */
class MarkedResponseCallbackOrderTest {
    @ParameterizedTest
    @ValueSource(strings={"http-only","callback-first","http-first"})
    void theFirstCompletionIsTheAnswerAndTheSecondChangesNothing(String order) throws Exception {
        boolean callbackFirst=order.equals("callback-first");
        var requestStarted=new CountDownLatch(1);var releaseResponse=new CountDownLatch(1);var httpFinished=new CountDownLatch(1);
        try(var server=new MockWebServer()) {
            server.setDispatcher(new okhttp3.mockwebserver.Dispatcher() {
                @Override public MockResponse dispatch(RecordedRequest request) throws InterruptedException {
                    requestStarted.countDown();
                    if(!releaseResponse.await(5,TimeUnit.SECONDS)) return new MockResponse().setResponseCode(500);
                    return new MockResponse().setResponseCode(202).setBody("\"hello\"")
                            .addHeader("Content-Type","text/plain").addHeader("X-NanoFaaS-Function-Status","true");
                }
            });server.start();
            var store=ExecutionFixtures.store();var metrics=new Metrics(new SimpleMeterRegistry(), new FunctionCapacityRegistry());
            var runtime=TestWaiterCapacity.runtime(store,ExecutionFixtures.keysOf(store),metrics,"fn");
            var external=new ExternalDispatcher(WebClient.create()) {
                @Override public CompletableFuture<DispatchResult> dispatch(InvocationTask task) {
                    return super.dispatch(task).whenComplete((result,error)->httpFinished.countDown());
                }
            };
            var handler=ServiceFixtures.completionHandler(store,null,DispatchFixtures.router(new LocalDispatcher(),external),metrics);
            var coordinator=new ReactiveInvocationCoordinator(null,metrics,null,null,handler,new InvocationResponseMapper(),runtime.waiters());
            var spec=new FunctionSpec("fn","img",List.of(),Map.of(),null,5000,1,10,0,server.url("/invoke").toString(),ExecutionMode.EXTERNAL,null,null,null);
            var request=new InvocationRequest("p",Map.of());
            var lookup=runtime.factory().createOrReuseExecution("fn",spec,request,"key",null,InvocationKind.SYNC);
            var waiting=coordinator.invoke(lookup,spec,5000).toFuture();
            var callback=InvocationResult.successWithEnvelope("legacy",201,Map.of("Content-Type","text/plain"),null);
            String expectedOutput=callbackFirst?"legacy":"hello";int expectedStatus=callbackFirst?201:202;
            try {
                assertThat(requestStarted.await(2,TimeUnit.SECONDS)).isTrue();
                String id=lookup.executionRecord().executionId();
                if(callbackFirst) handler.completeExecution(id,callback);
                releaseResponse.countDown();
                var answer=waiting.get(3,TimeUnit.SECONDS).response();
                if(order.equals("http-first")) handler.completeExecution(id,callback);
                assertThat(httpFinished.await(2,TimeUnit.SECONDS)).isTrue();
                assertThat(answer.output()).isEqualTo(expectedOutput);assertThat(answer.statusCode()).isEqualTo(expectedStatus);
                assertThat(answer.headers()).containsEntry("Content-Type","text/plain");
                var replay=coordinator.invoke(runtime.factory().createOrReuseExecution("fn",spec,request,"key",null,InvocationKind.SYNC),spec,5000).block();
                assertThat(replay.response().output()).isEqualTo(expectedOutput);
                assertThat(replay.response().statusCode()).isEqualTo(answer.statusCode());
                // The shared answer is published before the terminal record is removed.
                await().atMost(2,TimeUnit.SECONDS).untilAsserted(() -> assertThat(ExecutionFixtures.inFlight(store)).isZero());
            } finally { releaseResponse.countDown();waiting.cancel(true); }
        }
    }
}
