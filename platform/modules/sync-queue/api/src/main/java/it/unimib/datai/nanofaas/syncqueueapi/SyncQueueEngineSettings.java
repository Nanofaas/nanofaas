package it.unimib.datai.nanofaas.syncqueueapi;

import java.time.Duration;

/** Startup settings for the shared engine when the sync queue is installed. */
public record SyncQueueEngineSettings(int maxDepth, Duration throughputWindow, int perFunctionMinSamples) {}
