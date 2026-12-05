package dev.daemon.gateway.config;

public class GatewayException extends RuntimeException {
    private final int status;
    private final String code;

    public GatewayException(int status, String code, String safeMessage) {
        super(safeMessage);
        this.status = status;
        this.code = code;
    }

    public int status() { return status; }
    public String code() { return code; }
}
