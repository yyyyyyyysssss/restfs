package io.restfs.storage;

import java.util.UUID;

/** Propagate only opaque instance IDs, never the inbound DAV credentials. */
public final class DavLoop {
    public static final String HEADER = "X-RestFS-Dav-Hop";
    private static final String ID = UUID.randomUUID().toString();
    private static final ThreadLocal<String> hops = new ThreadLocal<>();

    private DavLoop() {}

    public static boolean detected(String incoming) {
        if (incoming != null && (incoming.contains(ID) || incoming.length() > 300
                || !incoming.matches("[a-f0-9,-]+"))) return true;
        hops.set(incoming == null ? ID : incoming + "," + ID);
        return false;
    }

    static String chain() { return hops.get(); }
    public static void clear() { hops.remove(); }
}
