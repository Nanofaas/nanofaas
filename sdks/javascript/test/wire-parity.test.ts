import assert from "node:assert/strict";
import { test } from "node:test";

import { createRuntime } from "../src/index.js";
import { HandlerResponse } from "../src/response.js";
import type { Handler } from "../src/types.js";

// The frozen wire contract, shared with platform/libs/common (Java), sdks/python and sdks/go.
const MARKER_HEADER = "x-nanofaas-function-status";
const ENCODING_HEADER = "x-nanofaas-encoding";

async function invokeWith(handler: Handler): Promise<Response> {
    const runtime = createRuntime({ port: 0 });
    runtime.register("fn", handler);
    await runtime.start();
    try {
        return await fetch(`${runtime.baseUrl}/invoke`, {
            method: "POST",
            headers: { "content-type": "application/json", "x-execution-id": "exec-1" },
            body: JSON.stringify({ input: "payload" }),
        });
    } finally {
        await runtime.stop();
    }
}

test("the runtime emits the exact marker header names", async () => {
    const response = await invokeWith(() => new HandlerResponse("x", 201, {}, "base64"));

    assert.equal(response.headers.get(MARKER_HEADER), "true");
    assert.equal(response.headers.get(ENCODING_HEADER), "base64");
});

