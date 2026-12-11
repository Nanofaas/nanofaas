import assert from "node:assert/strict";
import { test } from "node:test";

import { createRuntime } from "../src/index.js";

async function withRuntime() {
    const runtime = createRuntime({ port: 0 });
    runtime.register("echo", async (_ctx, req) => req.input);
    await runtime.start();
    return runtime;
}

test("invalid json returns 400 with INVALID_JSON", async () => {
    const runtime = await withRuntime();
    try {
        const response = await fetch(`${runtime.baseUrl}/invoke`, {
            method: "POST",
            headers: {
                "content-type": "application/json",
                "x-execution-id": "exec-invalid-json",
            },
            body: "{",
        });

        assert.equal(response.status, 400);
        assert.deepEqual(await response.json(), {
            error: {
                code: "INVALID_JSON",
                message: "Request body must be valid JSON",
            },
        });
    } finally {
        await runtime.stop();
    }
});

test("invalid json without an execution id is still INVALID_JSON", async () => {
    const previous = process.env.EXECUTION_ID;
    delete process.env.EXECUTION_ID;
    const runtime = await withRuntime();
    try {
        const response = await fetch(`${runtime.baseUrl}/invoke`, {
            method: "POST",
            headers: { "content-type": "application/json" },
            body: "{",
        });

        assert.equal(response.status, 400);
        assert.equal((await response.json()).error.code, "INVALID_JSON");
    } finally {
        await runtime.stop();
        if (previous !== undefined) process.env.EXECUTION_ID = previous;
    }
});

test("a valid body without an execution id is EXECUTION_ID_REQUIRED", async () => {
    const previous = process.env.EXECUTION_ID;
    delete process.env.EXECUTION_ID;
    const runtime = await withRuntime();
    try {
        const response = await fetch(`${runtime.baseUrl}/invoke`, {
            method: "POST",
            headers: { "content-type": "application/json" },
            body: JSON.stringify({ input: "x" }),
        });

        assert.equal(response.status, 400);
        assert.equal((await response.json()).error.code, "EXECUTION_ID_REQUIRED");
    } finally {
        await runtime.stop();
        if (previous !== undefined) process.env.EXECUTION_ID = previous;
    }
});

test("metadata must be a string map", async () => {
    const runtime = await withRuntime();
    try {
        const response = await fetch(`${runtime.baseUrl}/invoke`, {
            method: "POST",
            headers: {
                "content-type": "application/json",
                "x-execution-id": "exec-invalid-metadata",
            },
            body: JSON.stringify({
                input: { ok: true },
                metadata: { attempt: 1 },
            }),
        });

        assert.equal(response.status, 400);
        assert.deepEqual(await response.json(), {
            error: {
                code: "INVALID_JSON",
                message: "Invocation metadata must be a string map",
            },
        });
    } finally {
        await runtime.stop();
    }
});

test("null metadata is treated as absent metadata", async () => {
    const runtime = await withRuntime();
    try {
        const response = await fetch(`${runtime.baseUrl}/invoke`, {
            method: "POST",
            headers: {
                "content-type": "application/json",
                "x-execution-id": "exec-null-metadata",
            },
            body: JSON.stringify({
                input: { ok: true },
                metadata: null,
            }),
        });

        assert.equal(response.status, 200);
        assert.deepEqual(await response.json(), { ok: true });
    } finally {
        await runtime.stop();
    }
});


test("an envelope without input reaches the handler as null input", async () => {
    const runtime = await withRuntime();
    try {
        const response = await fetch(`${runtime.baseUrl}/invoke`, {
            method: "POST",
            headers: { "content-type": "application/json", "x-execution-id": "exec-no-input" },
            body: JSON.stringify({ metadata: { source: "contract" }, future: 1 }),
        });
        assert.equal(response.status, 200);
        assert.equal(await response.json(), null);
    } finally {
        await runtime.stop();
    }
});
