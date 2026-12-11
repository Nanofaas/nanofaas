import { execFileSync } from "node:child_process";
import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";
import { createServer, request } from "node:http";
import { resolve } from "node:path";
import { test } from "node:test";
import { HandlerResponse, createRuntime, type JsonValue } from "../src/index.js";

execFileSync("python3", [resolve("..", "runtime-contract", "validate_saturation_wire_corpus.py"), resolve("..", "runtime-contract", "failure-wire-corpus.json")], { timeout: 10000 });
const corpus = JSON.parse(await readFile(resolve("..", "runtime-contract", "failure-wire-corpus.json"), "utf8"));
type Expected = { httpStatus: number; errorCode: string | null; handlerStarted: boolean; callbackRequests: number };
const expectations = Object.fromEntries(Object.entries(corpus.contractDefinitions).map(([name, definition]) =>
    [name, { ...definition as object, ...corpus.knownDifferences.javascript?.[name] } as Expected]));

/** Runs with the environment a pod would give the runtime, restoring it afterwards. */
async function withEnv(values: Record<string, string | undefined>, body: () => Promise<void>): Promise<void> {
    const previous = Object.fromEntries(Object.keys(values).map((key) => [key, process.env[key]]));
    const apply = (entries: Record<string, string | undefined>): void => {
        for (const [key, value] of Object.entries(entries)) {
            if (value === undefined) delete process.env[key]; else process.env[key] = value;
        }
    };
    apply(values);
    try { await body(); } finally { apply(previous); }
}

for (const source of corpus.callbackSources as string[]) {
    test(`shared failure corpus over HTTP only, callback source ${source}`, { timeout: 10 * corpus.config.deadlineMs }, async () => {
        let callbacks = 0;
        const receiver = createServer((req, res) => {
            callbacks += 1;
            req.resume();
            req.on("end", () => res.writeHead(204).end());
        });
        await new Promise<void>((done) => receiver.listen(0, "127.0.0.1", done));
        const address = receiver.address();
        assert.ok(address && typeof address !== "string");
        const callbackUrl = `http://127.0.0.1:${address.port}${corpus.config.legacyCallbackPath.replace("/seed:complete", "")}`;
        const env = {
            CALLBACK_URL: source === "env" || source === "both" ? callbackUrl : undefined,
            EXECUTION_ID: undefined,
            NANOFAAS_HANDLER_TIMEOUT: String(corpus.config.handlerTimeoutMs),
            NANOFAAS_BODY_READ_TIMEOUT: String(corpus.config.bodyReadTimeoutMs),
            NANOFAAS_MAX_OUTPUT_BYTES: String(corpus.config.maxOutputBytes),
        };
        try {
        await withEnv(env, async () => {
            const runtime = createRuntime({ port: 0, handleSignals: false });
            let behaviour = "success";
            let starts = 0;
            runtime.register("failure", async (ctx) => {
                starts += 1;
                switch (behaviour) {
                    case "handler-error": throw new Error("contract failure");
                    case "handler-timeout":
                        await new Promise<void>((done) => ctx.signal.addEventListener("abort", () => done(), { once: true }));
                        throw new Error("aborted");
                    case "output-too-large": return "x".repeat(corpus.config.maxOutputBytes + 1);
                    case "envelope-serialization-failure": {
                        const circular: Record<string, unknown> = {}; circular.self = circular;
                        return new HandlerResponse(circular as JsonValue, 201);
                    }
                    default: return corpus.successOutput;
                }
            });
            await runtime.start();
            try {
                const invoke = async (name: string, withId: boolean, malformed = ""): Promise<void> => {
                    const expected = expectations[name]!;
                    behaviour = name;
                    const before = starts;
                    const headers: Record<string, string> = {
                        "content-type": "application/json",
                        "x-dispatch-attempt": String(corpus.config.dispatchAttempt),
                        "x-trace-id": corpus.config.traceId,
                    };
                    if (withId) headers["x-execution-id"] = corpus.config.executionId;
                    if (source === "header" || source === "both") headers["x-callback-url"] = callbackUrl;
                    let response: { status: number; body: any; marker: string | null };
                    if (name === "ingress-io-timeout") {
                        response = await new Promise((done, fail) => {
                            const upload = request(`${runtime.baseUrl}/invoke`, { method: "POST", headers: { ...headers, "content-length": "64" } }, (res) => {
                                let text = ""; res.on("data", (chunk) => text += chunk);
                                res.on("end", () => { upload.destroy(); done({ status: res.statusCode!, body: JSON.parse(text), marker: null }); });
                            });
                            upload.on("error", fail); upload.write("{");
                        });
                    } else {
                        const body = name === "malformed-invocation-json" ? malformed : JSON.stringify(corpus.invocationEnvelope.valid);
                        const res = await fetch(`${runtime.baseUrl}/invoke`, { method: "POST", headers, body });
                        response = { status: res.status, body: await res.json(), marker: res.headers.get("x-nanofaas-function-status") };
                    }
                    assert.equal(response.status, expected.httpStatus, `${name} ${malformed}: ${JSON.stringify(response.body)}`);
                    assert.equal(starts !== before, expected.handlerStarted, `${name}: handler start`);
                    if (expected.errorCode) {
                        assert.equal(response.body.error?.code, expected.errorCode, `${name} ${malformed}`);
                        assert.ok(response.body.error.message, `${name}: message`);
                        assert.equal(response.marker, null, `${name}: no function marker on a platform error`);
                    } else {
                        assert.deepEqual(response.body, corpus.successOutput);
                    }
                };
                for (const name of Object.keys(expectations)) {
                    const ids = name === "malformed-invocation-json"
                        ? (corpus.invocationEnvelope.malformedExecutionIds as string[]).map((id) => id === "present")
                        : [true];
                    const bodies: string[] = name === "malformed-invocation-json" ? corpus.invocationEnvelope.malformedBodies : [""];
                    for (const malformed of bodies) {
                        for (const withId of ids) {
                            await invoke(name, withId, malformed);
                            await invoke(corpus.followUpCase, true);
                        }
                    }
                }
                const deadline = Date.now() + corpus.config.deadlineMs;
                for (;;) {
                    const metrics = await (await fetch(`${runtime.baseUrl}/metrics`)).text();
                    const drained = Object.entries(corpus.finalCounters).every(([key, value]) => {
                        const metric = `runtime_${key.replace(/[A-Z]/g, (c) => `_${c.toLowerCase()}`)}`;
                        return Number(metrics.match(new RegExp(`^${metric} (\\d+)$`, "m"))?.[1]) === value;
                    });
                    if (drained) break;
                    assert.ok(Date.now() < deadline, "runtime resources did not drain");
                    await new Promise<void>((done) => setTimeout(done, 5));
                }
            } finally {
                await runtime.stop();
            }
            await new Promise<void>((done) => setTimeout(done, 100));
            assert.equal(callbacks, 0, "warm invocations must not send callbacks");
        });
        } finally {
            receiver.closeAllConnections();
            await new Promise<void>((done) => receiver.close(() => done()));
        }
    });
}
