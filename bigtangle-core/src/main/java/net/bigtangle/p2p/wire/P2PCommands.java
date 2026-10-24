package net.bigtangle.p2p.wire;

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

    public static final int MAX_COMMAND_LENGTH = 12;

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
}
