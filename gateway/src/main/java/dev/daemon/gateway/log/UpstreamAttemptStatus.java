package dev.daemon.gateway.log;

public enum UpstreamAttemptStatus {
    DISPATCHING,
    SUCCEEDED,
    RETRYABLE_ERROR,
    CLIENT_ERROR,
    STREAM_ABORTED,
    UNKNOWN_OUTCOME
}
