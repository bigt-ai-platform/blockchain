package net.bigtai.p2p.wire;

import java.util.Set;

/** Bitcoin-style command names carried in the 12-byte header field. */
public final class P2PCommands {

    public static final String VERSION = "version";
    public static final String VERACK = "verack";
    public static final String ADDR = "addr";
    public static final String GETADDR = "getaddr";
    public static final String INV = "inv";
    public static final String GETDATA = "getdata";
    public static final String BLOCK = "block";
    public static final String TX = "tx";
    public static final String ATTESTATION = "attestation";
    public static final String GETHEADERS = "getheaders";
    public static final String HEADERS = "headers";
    public static final String PING = "ping";
    public static final String PONG = "pong";

    /**
     * A.11/R26 snapshot wire command names. They are ordinary lowercase commands
     * (valid per {@link #isValid}) carried by the existing Bitcoin-style P2P
     * framing; no framing change is needed.
     */
    public static final String SNAPREQ = "snapreq";
    public static final String SNAPOFF = "snapoff";
    public static final String SNAPBOD = "snapbod";
    public static final String SNAPMNF = "snapmnf";
    public static final String SNAPCHNK = "snapchnk";
    public static final String SNAPPRF = "snapprf";
    public static final String SNAPABS = "snapabs";
    public static final String SNAPQC = "snapqc";
    public static final String SNAPVOTE = "snapvote";
    public static final String SNAPREJ = "snaprej";

    public static final int MAX_COMMAND_LENGTH = 12;

    private static final Set<String> SNAPSHOT_COMMANDS = Set.of(
            SNAPREQ, SNAPOFF, SNAPBOD, SNAPMNF, SNAPCHNK, SNAPPRF, SNAPABS, SNAPQC,
            SNAPVOTE, SNAPREJ);

    private P2PCommands() {
    }

    /** Bitcoin rule: 1..12 lowercase ASCII letters/digits. */
    public static boolean isValid(String command) {
        if (command == null || command.isEmpty() || command.length() > MAX_COMMAND_LENGTH) {
            return false;
        }
        for (int i = 0; i < command.length(); i++) {
            char c = command.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9');
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    public static void requireValid(String command) {
        if (!isValid(command)) {
            throw new IllegalArgumentException("invalid P2P command: " + command);
        }
    }

    /** True for one of the ten A.11/R26 snapshot wire commands. */
    public static boolean isSnapshotCommand(String command) {
        return command != null && SNAPSHOT_COMMANDS.contains(command);
    }

    /** Immutable set of the snapshot command names. */
    public static Set<String> snapshotCommands() {
        return SNAPSHOT_COMMANDS;
    }
}
