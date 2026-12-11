import assert from "node:assert/strict";
import { request, type ClientRequest } from "node:http";
import { readFile } from "node:fs/promises";
import { resolve } from "node:path";
import { test } from "node:test";

import { createRuntime, type Runtime } from "../src/index.js";

type RuntimeCounters = {
    activeHandlers: number;
    inputBytes: number;
    outputBytes: number;
};
type CorpusRequest = {
    id: string;
    role: "invoke" | "health";
    method: string;
    path: string;
    metadata: {
        executionId: string | null;
        dispatchAttempt: number | null;
        traceId: string | null;
    };
    payload: { inputBytes: number; relationToInputLimit: string };
};
type ExpectedResponse = {
    requestId: string;
    connectionOutcome: "response" | "client-disconnected";
    status: number;
    body: unknown;
    requiredHeaders: Record<string, string>;
};
type Scenario = {
    id: string;
    kind: string;
    runtimeConfigRef: string;
    requests: CorpusRequest[];
    backend: {
        handlers: Array<{ requestId: string; behavior: string }>;
    };
    harness: {
        barriers: Array<{ id: string; initialState: "closed" }>;
        actions: Array<{
            sequence: number;
            actor: string;
            action: string;
            requestId: string | null;
            barrier: string | null;
        }>;
    };
    initialCounters: RuntimeCounters;
    expected: {
        responses: ExpectedResponse[];
        handlers: Array<{
            requestId: string;
            started: boolean;
            cancelRequested: boolean;
            terminal: string;
        }>;
        identity: { executionId: string | null; requestDispatchAttempts: number[]; runtimeRedispatchCount: number };
        observations: string[];
        finalCounters: RuntimeCounters;
    };
    deadlineMs: number;
};
type Corpus = {
    runtimeConfigurations: Record<string, {
        maxConcurrentHandlers: number;
        maxInputBytes: number;
        maxOutputBytes: number;
        handlerTimeoutMs: number;
        bodyReadTimeoutMs: number;
        shutdownTimeoutMs: number;
    }>;
    scenarios: Scenario[];
};
type ActualResponse = {
    connectionOutcome: "response" | "client-disconnected";
    status: number;
    body: unknown;
    headers: Headers;
};
type HandlerObservation = { started: boolean; cancelRequested: boolean; terminal: string };

const corpus = JSON.parse(
    await readFile(resolve("..", "runtime-contract", "saturation-wire-corpus.json"), "utf8"),
) as Corpus;

function deferred(): { promise: Promise<void>; resolve: () => void } {
    let resolvePromise!: () => void;
    const promise = new Promise<void>((resolve) => { resolvePromise = resolve; });
    return { promise, resolve: resolvePromise };
}

async function waitUntil(predicate: () => boolean | Promise<boolean>, deadlineMs: number, label: string): Promise<void> {
    const deadline = Date.now() + deadlineMs;
    while (Date.now() <= deadline) {
        if (await predicate()) return;
        await new Promise<void>((resolvePromise) => setImmediate(resolvePromise));
    }
    throw new Error(`deadline exceeded waiting for ${label}`);
}

function exactInvocationBody(requestFixture: CorpusRequest): string {
    const empty = JSON.stringify({ input: "", metadata: { requestId: requestFixture.id } });
    assert.ok(empty.length <= requestFixture.payload.inputBytes, `${requestFixture.id} fixture is too small`);
    return JSON.stringify({
        input: "x".repeat(requestFixture.payload.inputBytes - empty.length),
        metadata: { requestId: requestFixture.id },
    });
}

function metricValue(metrics: string, name: string): number {
    const match = metrics.match(new RegExp(`^${name} (\\d+)$`, "m"));
    if (!match) throw new Error(`metric ${name} not found`);
    return Number(match[1]);
}

async function runtimeCounters(runtime: Runtime): Promise<RuntimeCounters> {
    const metrics = await (await fetch(`${runtime.baseUrl}/metrics`)).text();
    return Object.fromEntries([
        "activeHandlers",
        "inputBytes",
        "outputBytes",
    ].map((name) => [
        name,
        metricValue(metrics, `runtime_${name.replace(/[A-Z]/g, (letter) => `_${letter.toLowerCase()}`)}`),
    ])) as RuntimeCounters;
}

async function invokeFixture(
    runtimeBaseUrl: string,
    requestFixture: CorpusRequest,
): Promise<ActualResponse> {
    if (requestFixture.role === "health") {
        const response = await fetch(`${runtimeBaseUrl}${requestFixture.path}`);
        return {
            connectionOutcome: "response",
            status: response.status,
            body: await response.json(),
            headers: response.headers,
        };
    }
    try {
        const headers: Record<string, string> = { "content-type": "application/json" };
        if (requestFixture.metadata.executionId !== null) {
            headers["x-execution-id"] = requestFixture.metadata.executionId;
        }
        if (requestFixture.metadata.dispatchAttempt !== null) {
            headers["x-dispatch-attempt"] = String(requestFixture.metadata.dispatchAttempt);
        }
        if (requestFixture.metadata.traceId !== null) {
            headers["x-trace-id"] = requestFixture.metadata.traceId;
        }
        const response = await fetch(`${runtimeBaseUrl}${requestFixture.path}`, {
            method: requestFixture.method,
            headers,
            body: exactInvocationBody(requestFixture),
        });
        return {
            connectionOutcome: "response",
            status: response.status,
            body: await response.json(),
            headers: response.headers,
        };
    } catch {
        return { connectionOutcome: "client-disconnected", status: 0, body: null, headers: new Headers() };
    }
}

function startCancelledInvocation(
    runtimeBaseUrl: string,
    requestFixture: CorpusRequest,
): { request: ClientRequest; response: Promise<ActualResponse> } {
    let clientRequest!: ClientRequest;
    const response = new Promise<ActualResponse>((resolvePromise) => {
        clientRequest = request(`${runtimeBaseUrl}${requestFixture.path}`, {
            method: requestFixture.method,
            headers: {
                "content-type": "application/json",
                "x-execution-id": requestFixture.metadata.executionId!,
                "x-dispatch-attempt": String(requestFixture.metadata.dispatchAttempt),
                "x-trace-id": requestFixture.metadata.traceId!,
            },
        }, (incoming) => {
            const chunks: Buffer[] = [];
            incoming.on("data", (chunk) => chunks.push(Buffer.from(chunk)));
            incoming.on("end", () => {
                if (settled) return;
                settled = true;
                const text = Buffer.concat(chunks).toString("utf8");
                resolvePromise({
                    connectionOutcome: "response",
                    status: incoming.statusCode ?? 0,
                    body: text === "" ? null : JSON.parse(text),
                    headers: new Headers(Object.entries(incoming.headers).flatMap(([name, value]) =>
                        value === undefined
                            ? []
                            : [[name, Array.isArray(value) ? value.join(", ") : value] as [string, string]])),
                });
            });
        });
        let settled = false;
        const disconnected = (): void => {
            if (settled) return;
            settled = true;
            resolvePromise({ connectionOutcome: "client-disconnected", status: 0, body: null, headers: new Headers() });
        };
        clientRequest.once("error", disconnected);
        clientRequest.once("close", disconnected);
        clientRequest.end(exactInvocationBody(requestFixture));
    });
    return { request: clientRequest, response };
}

function assertResponse(actual: ActualResponse, expected: ExpectedResponse): void {
    assert.equal(actual.connectionOutcome, expected.connectionOutcome);
    assert.equal(actual.status, expected.status);
    assert.deepEqual(actual.body, expected.body);
    for (const [name, value] of Object.entries(expected.requiredHeaders)) {
        const actualValue = actual.headers.get(name);
        if (name === "content-type") assert.ok(actualValue?.startsWith(value), `${name} mismatch`);
        else assert.equal(actualValue, value);
    }
}

async function runScenario(scenario: Scenario): Promise<void> {
    let startedAt = 0;
    const config = corpus.runtimeConfigurations[scenario.runtimeConfigRef]!;
    const handlerRelease = deferred();
    const harnessBarriers = new Map(scenario.harness.barriers.map((item) => [item.id, deferred()]));
    const handlerEntered = new Map(scenario.requests.map((item) => [item.id, deferred()]));
    const handlerObservations = new Map<string, HandlerObservation>(
        scenario.requests.map((item) => [item.id, { started: false, cancelRequested: false, terminal: "not-started" }]),
    );
    const handlerStartCounts = new Map<string, number>();
    const runtime = createRuntime({
        port: 0,
        maxConcurrentHandlers: config.maxConcurrentHandlers,
        maxInputBytes: config.maxInputBytes,
        maxOutputBytes: config.maxOutputBytes,
        handlerTimeoutMs: config.handlerTimeoutMs,
        bodyReadTimeoutMs: config.bodyReadTimeoutMs,
        shutdownTimeoutMs: config.shutdownTimeoutMs,
    });
    const handlerBehavior = new Map(scenario.backend.handlers.map((item) => [item.requestId, item.behavior]));
    runtime.register("corpus", async (context, invocation) => {
        const requestId = invocation.metadata?.requestId ?? "";
        if (requestId === "fixture-handler") {
            handlerEntered.get(requestId)?.resolve();
            await handlerRelease.promise;
            return { fixture: true };
        }
        const observation = handlerObservations.get(requestId)!;
        handlerStartCounts.set(requestId, (handlerStartCounts.get(requestId) ?? 0) + 1);
        observation.started = true;
        handlerEntered.get(requestId)?.resolve();
        context.signal.addEventListener("abort", () => {
            observation.cancelRequested = true;
            observation.terminal = scenario.harness.actions.some((item) =>
                item.action === "cancel-request" && item.requestId === requestId)
                ? "cancelled"
                : "timed-out";
        }, { once: true });
        const behavior = handlerBehavior.get(requestId);
        if (behavior === "fail") {
            observation.terminal = "failed";
            throw new Error("fixture handler failure");
        }
        if (behavior === "block-until-cancelled") {
            await new Promise<void>((resolvePromise) => {
                if (context.signal.aborted) resolvePromise();
                else context.signal.addEventListener("abort", () => resolvePromise(), { once: true });
            });
            return null;
        }
        if (scenario.kind === "output-too-large") {
            observation.terminal = "output-rejected";
            return "x".repeat(config.maxOutputBytes + 1);
        }
        observation.terminal = "succeeded";
        return { result: "ok" };
    });

    const actualResponses = new Map<string, ActualResponse>();
    const pendingResponses = new Map<string, Promise<ActualResponse>>();
    const cancellableRequests = new Map<string, ClientRequest>();
    const requestById = new Map(scenario.requests.map((item) => [item.id, item]));
    const observed = new Set<string>();
    let runtimeBaseUrl = "";
    let stopPromise: Promise<void> | undefined;
    let stopped = false;
    let initialCountersAsserted = false;
    let fixtureHandlerResponse: Promise<ActualResponse> | undefined;

    const assertInitialCounters = async (): Promise<void> => {
        if (initialCountersAsserted) return;
        assert.deepEqual(await runtimeCounters(runtime), scenario.initialCounters);
        initialCountersAsserted = true;
        // Fixture startup and the first fetch initialization are outside the lifecycle budget.
        startedAt = Date.now();
    };
    const fillHandler = async (): Promise<void> => {
        const entered = deferred();
        handlerEntered.set("fixture-handler", entered);
        const fixture: CorpusRequest = {
            id: "fixture-handler",
            role: "invoke",
            method: "POST",
            path: "/invoke",
            metadata: { executionId: "fixture-handler", dispatchAttempt: 1, traceId: null },
            payload: {
                inputBytes: scenario.initialCounters.inputBytes,
                relationToInputLimit: "below-limit",
            },
        };
        fixtureHandlerResponse = invokeFixture(runtimeBaseUrl, fixture);
        void fixtureHandlerResponse.catch(() => undefined);
        await entered.promise;
    };

    const actions = [...scenario.harness.actions].sort((left, right) => left.sequence - right.sequence);
    assert.deepEqual(actions.map((item) => item.sequence), actions.map((_, index) => index + 1));

    const executeAction = async (action: Scenario["harness"]["actions"][number]): Promise<void> => {
        if (["send-request", "probe-health", "begin-stop"].includes(action.action)) {
            await assertInitialCounters();
        }
        switch (action.action) {
        case "start-runtime":
            await runtime.start();
            runtimeBaseUrl = runtime.baseUrl;
            return;
        case "fill-handler-capacity":
            await fillHandler();
            return;
        case "send-request": {
            const requestFixture = requestById.get(action.requestId!)!;
            const willCancel = actions.some((item) =>
                item.action === "cancel-request" && item.requestId === requestFixture.id);
            const pending = startCancelledInvocation(runtimeBaseUrl, requestFixture);
            pendingResponses.set(requestFixture.id, pending.response);
            if (willCancel) {
                cancellableRequests.set(requestFixture.id, pending.request);
            }
            return;
        }
        case "probe-health": {
            const requestFixture = requestById.get(action.requestId!)!;
            pendingResponses.set(
                requestFixture.id,
                invokeFixture(runtimeBaseUrl, requestFixture),
            );
            return;
        }
        case "await-response":
            actualResponses.set(action.requestId!, await pendingResponses.get(action.requestId!)!);
            return;
        case "await-barrier":
            if (action.barrier === "handler-started") {
                await handlerEntered.get(action.requestId!)!.promise;
            } else {
                await harnessBarriers.get(action.barrier!)!.promise;
            }
            return;
        case "cancel-request":
            cancellableRequests.get(action.requestId!)!.destroy();
            actualResponses.set(action.requestId!, await pendingResponses.get(action.requestId!)!);
            return;
        case "begin-stop":
            stopPromise = runtime.stop();
            if (action.barrier) harnessBarriers.get(action.barrier)!.resolve();
            return;
        case "await-stop":
            await stopPromise!;
            stopped = true;
            if (scenario.expected.observations.includes("stop-complete")) {
                observed.add("stop-complete");
            }
            return;
        case "start-runtime-again":
            await runtime.start();
            runtimeBaseUrl = runtime.baseUrl;
            stopped = false;
            observed.add("restart-complete");
            return;
        case "drain-handlers":
            handlerRelease.resolve();
            if (fixtureHandlerResponse) await fixtureHandlerResponse;
            return;
        case "control-plane-redispatch":
            return;
        default:
            throw new Error(`unsupported corpus harness action: ${action.action}`);
        }
    };

    try {
        for (const action of actions) await executeAction(action);
        await assertInitialCounters();

        handlerRelease.resolve();
        if (fixtureHandlerResponse) await fixtureHandlerResponse;

        if (stopped) {
            await runtime.start();
            runtimeBaseUrl = runtime.baseUrl;
            stopped = false;
        }
        let finalCounters: RuntimeCounters;
        await waitUntil(async () => {
            finalCounters = await runtimeCounters(runtime);
            return Object.entries(scenario.expected.finalCounters).every(([name, value]) =>
                finalCounters[name as keyof RuntimeCounters] === value);
        }, scenario.deadlineMs, `${scenario.id} final counters`);
        const elapsedMs = Date.now() - startedAt;
        assert.deepEqual(finalCounters!, scenario.expected.finalCounters);
        if (Object.values(finalCounters!).every((value) => value === 0)) observed.add("counters-zero");

        for (const expected of scenario.expected.responses) {
            const actual = actualResponses.get(expected.requestId)!;
            assertResponse(actual, expected);
            observed.add(expected.connectionOutcome === "response" ? "wire-response" : "no-wire-response");
            if (requestById.get(expected.requestId)?.role === "health" && actual.status === 200) {
                observed.add("health-response");
            }
        }
        for (const expected of scenario.expected.handlers) {
            const actual = handlerObservations.get(expected.requestId)!;
            assert.deepEqual(actual, {
                started: expected.started,
                cancelRequested: expected.cancelRequested,
                terminal: expected.terminal,
            });
            if (actual.started) observed.add("handler-start");
            if (actual.cancelRequested) observed.add("handler-cancel");
        }
        const requestDispatchAttempts = scenario.requests
            .map((item) => item.metadata.dispatchAttempt)
            .filter((item): item is number => item !== null);
        assert.deepEqual(requestDispatchAttempts, scenario.expected.identity.requestDispatchAttempts);
        assert.ok(scenario.requests.every((item) =>
            item.metadata.executionId === null
            || item.metadata.executionId === scenario.expected.identity.executionId));
        const sentRequestCounts = new Map<string, number>();
        for (const action of actions.filter((item) => item.action === "send-request")) {
            sentRequestCounts.set(action.requestId!, (sentRequestCounts.get(action.requestId!) ?? 0) + 1);
        }
        const runtimeRedispatchCount = [...handlerStartCounts].reduce(
            (sum, [requestId, count]) => sum + Math.max(0, count - (sentRequestCounts.get(requestId) ?? 0)),
            0,
        );
        assert.equal(runtimeRedispatchCount, scenario.expected.identity.runtimeRedispatchCount);
        if (
            runtimeRedispatchCount === 0
            && scenario.expected.observations.includes("runtime-redispatch-zero")
        ) observed.add("runtime-redispatch-zero");

        assert.deepEqual([...observed].sort(), [...scenario.expected.observations].sort());
        assert.ok(elapsedMs <= scenario.deadlineMs, `${scenario.id} exceeded corpus deadline`);
    } finally {
        handlerRelease.resolve();
        for (const clientRequest of cancellableRequests.values()) clientRequest.destroy();
        await runtime.stop();
    }
}

for (const scenario of corpus.scenarios) {
    test(`createRuntime executes saturation corpus: ${scenario.id}`, {
        timeout: scenario.deadlineMs + 1_000,
        concurrency: false,
    }, async () => runScenario(scenario));
}
