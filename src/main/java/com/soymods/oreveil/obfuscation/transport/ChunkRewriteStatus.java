package com.soymods.oreveil.obfuscation.transport;

public record ChunkRewriteStatus(State state, String reason) {
    public enum State {
        ACTIVE,
        DISABLED,
        UNSUPPORTED
    }

    public static ChunkRewriteStatus active(String reason) {
        return new ChunkRewriteStatus(State.ACTIVE, reason);
    }

    public static ChunkRewriteStatus disabled(String reason) {
        return new ChunkRewriteStatus(State.DISABLED, reason);
    }

    public static ChunkRewriteStatus unsupported(String reason) {
        return new ChunkRewriteStatus(State.UNSUPPORTED, reason);
    }

    public String displayName() {
        return switch (state) {
            case ACTIVE -> "active";
            case DISABLED -> "disabled";
            case UNSUPPORTED -> "unsupported";
        };
    }
}
