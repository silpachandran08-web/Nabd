package com.nabd.hms.clinical;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * CLN-035: collects where the safety checks of ONE signing came from (remote service, local rules, or both) and the rule
 * versions used, so the signed prescription can record them. Thread-bound and opened by the caller around its checks
 * (try-with-resources); outside a run the port still checks, it just stamps nothing.
 */
final class CdsRun implements AutoCloseable {

    private static final ThreadLocal<CdsRun> CURRENT = new ThreadLocal<>();

    private final Set<String> sources = new TreeSet<>();
    private final Map<String, String> ruleVersions = new TreeMap<>();
    private final List<String> requestHashes = new ArrayList<>();
    private boolean remoteFailed;

    static CdsRun begin() {
        CdsRun run = new CdsRun();
        CURRENT.set(run);
        return run;
    }

    static CdsRun current() {
        return CURRENT.get();
    }

    /** After one line fell back, the rest of this run goes local at once: a slow service must not cost 800 ms per line. */
    boolean remoteFailed() {
        return remoteFailed;
    }

    void remote(Map<String, String> versions, String requestHash) {
        sources.add("remote");
        ruleVersions.putAll(versions);
        requestHashes.add(requestHash);
    }

    void local(String dictionaryLabel, boolean fellBack) {
        sources.add("local");
        ruleVersions.put("localDictionary", dictionaryLabel);
        remoteFailed |= fellBack;
    }

    /** 'local' when nothing was checked remotely (also when no check ran at all: the local rules gate the signing). */
    String source() {
        return sources.size() > 1 ? "mixed" : sources.contains("remote") ? "remote" : "local";
    }

    Map<String, String> ruleVersions() {
        return ruleVersions;
    }

    List<String> requestHashes() {
        return requestHashes;
    }

    @Override
    public void close() {
        CURRENT.remove();
    }
}
