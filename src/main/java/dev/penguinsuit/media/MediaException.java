package dev.penguinsuit.media;

public final class MediaException extends java.io.IOException {
    private final String detail;
    public MediaException(String reason) { this(reason, ""); }
    public MediaException(String reason, long actual, long limit) {
        this(reason, " actual=" + actual + " limit=" + limit);
    }
    private MediaException(String reason, String detail) { super(reason); this.detail = detail; }
    public String diagnostic() { return getMessage() + detail; }
}
