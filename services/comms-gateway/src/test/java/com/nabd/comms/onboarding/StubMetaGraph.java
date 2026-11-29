package com.nabd.comms.onboarding;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** COM-017: stand-in for Meta's Graph API behind {@link MetaGraph}. Records every call (with the token it was given) so tests can check what went where. */
public class StubMetaGraph implements MetaGraph {

    public static final String TOKEN = "EAAB-test-token-not-real-0001";
    public static final String CODE = "signup-code-not-real-0001";

    public volatile String validCode = CODE;
    public volatile boolean exchangeDown;
    public volatile int registerFailures;      // the next n register calls fail transiently
    public volatile String nameStatus = "PENDING_REVIEW";
    public volatile String phoneStatus = "CONNECTED";
    public final Map<String, Integer> permanentTemplateFailures = new HashMap<>(); // template name -> http status
    public final List<String> calls = Collections.synchronizedList(new ArrayList<>());
    public final List<String> tokensSeen = Collections.synchronizedList(new ArrayList<>());
    public final List<String> pinsSeen = Collections.synchronizedList(new ArrayList<>());
    public final List<String> templatesCreated = Collections.synchronizedList(new ArrayList<>());

    @Override
    public String exchangeCode(String code) {
        calls.add("exchange");
        if (exchangeDown) throw new MetaException("graph api unreachable", 503, false);
        if (!validCode.equals(code)) throw new MetaException("graph api answered 400", 400, true);
        return TOKEN;
    }

    @Override
    public void registerPhone(String token, String phoneNumberId, String pin) {
        calls.add("register");
        tokensSeen.add(token);
        pinsSeen.add(pin);
        if (registerFailures-- > 0) throw new MetaException("graph api answered 503", 503, false);
    }

    @Override
    public void subscribeApp(String token, String wabaId) {
        calls.add("subscribe:" + wabaId);
        tokensSeen.add(token);
    }

    @Override
    public PhoneInfo phoneInfo(String token, String phoneNumberId) {
        calls.add("phoneInfo");
        tokensSeen.add(token);
        return new PhoneInfo("+91 90000 00000", "Test Clinic", nameStatus, "VERIFIED", phoneStatus);
    }

    @Override
    public String createTemplate(String token, String wabaId, Template t) {
        calls.add("template:" + t.name());
        tokensSeen.add(token);
        Integer fail = permanentTemplateFailures.get(t.name());
        if (fail != null) throw new MetaException("graph api answered " + fail, fail, true);
        templatesCreated.add(t.name());
        return "tpl-" + t.name();
    }
}
