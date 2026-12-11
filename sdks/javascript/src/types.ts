import type { HandlerResponse } from "./response.js";

export type JsonPrimitive = string | number | boolean | null;

export type JsonValue =
    | JsonPrimitive
    | { [key: string]: JsonValue }
    | JsonValue[];

export type JsonObject = { [key: string]: JsonValue };

export type InvocationRequest = {
    input: JsonValue;
    metadata?: Record<string, string>;
    headers?: Record<string, string>;
};

export type ErrorInfo = {
    code: string;
    message: string;
};

export interface Logger {
    debug(message: string, fields?: Record<string, JsonValue>): void;
    info(message: string, fields?: Record<string, JsonValue>): void;
    warn(message: string, fields?: Record<string, JsonValue>): void;
    error(message: string, fields?: Record<string, JsonValue>): void;
}

export type HandlerContext = {
    executionId: string;
    traceId?: string;
    logger: Logger;
    signal: AbortSignal;
    isColdStart: boolean;
};

export type Handler = (
    ctx: HandlerContext,
    req: InvocationRequest,
) => JsonValue | HandlerResponse | Promise<JsonValue | HandlerResponse>;

export type RuntimeOptions = {
    port?: number;
    handlerTimeoutMs?: number;
    maxConcurrentHandlers?: number;
    maxInputBytes?: number;
    maxOutputBytes?: number;
    bodyReadTimeoutMs?: number;
    shutdownTimeoutMs?: number;
    functionHandler?: string;
    /**
     * Stop gracefully and exit on SIGTERM or SIGINT (default true). Set it to false when the
     * runtime is embedded in an application that owns the process signals.
     */
    handleSignals?: boolean;
};

export interface Runtime {
    register(name: string, handler: Handler): Runtime;
    start(): Promise<void>;
    stop(): Promise<void>;
    readonly port: number;
    readonly baseUrl: string;
}
