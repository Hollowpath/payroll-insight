package com.portfolio.hrpayroll.payroll.review;

import com.portfolio.hrpayroll.payroll.review.ReviewVocabulary.Check;
import com.portfolio.hrpayroll.payroll.review.ReviewVocabulary.Concept;
import com.portfolio.hrpayroll.payroll.review.ReviewVocabulary.Intent;
import com.portfolio.hrpayroll.payroll.review.ReviewVocabulary.NextStep;
import jakarta.annotation.PreDestroy;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The outbound payload, the strict reply validation, the bounded provider call and the built-in rule planner. */
@Component
class ReviewPlanning {
    private static final Logger LOG = LoggerFactory.getLogger(ReviewPlanning.class);
    static final int MAX_REPLY_BYTES = 2048;

    static final String SYSTEM = "You plan a read-only payroll investigation. You are given only coded topic words from a question, the "
            + "previous step's codes and the lists of allowed codes. You are given no names, amounts, dates or identifiers and you never write "
            + "an answer: the server computes and words everything. Pick the intent that best matches the codes (CLARIFY if it is unclear), "
            + "the checks to emphasise in order of importance, and at most three next steps. Reply with JSON only, exactly in this shape, using "
            + "only codes from the lists in the input: {\"intent\":\"NET_CHANGE_CAUSE\",\"checks\":[\"NET_TOTALS\"],\"next\":[\"EVIDENCE\"]}";

    record Plan(Intent intent, List<Check> checks, List<NextStep> next) {}

    /** {@code plan} is null when no provider is configured ({@code attempted} false) or its answer could not be used. */
    record Outcome(Plan plan, boolean attempted) {}

    private final ObjectProvider<ReviewPlanner> planner;
    private final long timeoutMillis;
    private final int dailyCap;
    private final Semaphore slots = new Semaphore(2);
    private final ExecutorService executor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "review-planner");
        t.setDaemon(true);
        return t;
    });
    private final JsonMapper mapper = new JsonMapper();
    private LocalDate day;
    private int calls;

    ReviewPlanning(ObjectProvider<ReviewPlanner> planner, @Value("${hrpayroll.review.planner.timeout:8s}") Duration timeout,
                   @Value("${hrpayroll.review.planner.daily-call-cap:50}") int dailyCap) {
        this.planner = planner;
        this.timeoutMillis = timeout.toMillis();
        this.dailyCap = dailyCap;
    }

    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
    }

    boolean configured() {
        return planner.getIfAvailable() != null;
    }

    /** Built by positive allowlist: enum names and booleans only. Nothing here can carry a name, number, amount or free text. */
    String payload(boolean malay, List<Concept> tokens, Intent previousIntent, List<Check> previousChecks, boolean employeeContext) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("language", malay ? "ms" : "en");
        m.put("tokens", names(tokens));
        m.put("previousIntent", previousIntent == null ? null : previousIntent.name());
        m.put("previousChecks", names(previousChecks));
        m.put("hasEmployeeContext", employeeContext);
        m.put("availableIntents", names(Arrays.asList(Intent.values())));
        m.put("availableChecks", names(Arrays.asList(Check.values())));
        m.put("availableNext", names(Arrays.asList(NextStep.values())));
        return mapper.writeValueAsString(m);
    }

    private static List<String> names(List<? extends Enum<?>> values) {
        return values.stream().map(Enum::name).toList();
    }

    Outcome ask(String user) {
        ReviewPlanner p = planner.getIfAvailable();
        if (p == null) return new Outcome(null, false);
        if (!slots.tryAcquire()) return new Outcome(null, true);
        if (!withinCap()) {
            slots.release();
            return new Outcome(null, true);
        }
        Future<String> call;
        try {
            // The slot is released when the call really ends, so stuck calls cannot pile up.
            call = executor.submit(() -> {
                try {
                    return p.reply(SYSTEM, user);
                } finally {
                    slots.release();
                }
            });
        } catch (RuntimeException e) {
            slots.release();
            return new Outcome(null, true);
        }
        try {
            Plan plan = parse(call.get(timeoutMillis, TimeUnit.MILLISECONDS));
            if (plan == null) LOG.warn("Review planner reply was not usable; the built-in rules answered");
            return new Outcome(plan, true);
        } catch (InterruptedException e) {
            call.cancel(true);
            Thread.currentThread().interrupt();
            return new Outcome(null, true);
        } catch (Exception e) {
            call.cancel(true);
            // Only the exception type: a provider message could quote the request or the reply.
            LOG.warn("Review planner call failed ({}); the built-in rules answered", e.getClass().getSimpleName());
            return new Outcome(null, true);
        }
    }

    private synchronized boolean withinCap() {
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        if (!today.equals(day)) {
            day = today;
            calls = 0;
        }
        if (calls >= dailyCap) return false;
        calls++;
        return true;
    }

    /** Exactly {@code {"intent":..,"checks":[..],"next":[..]}} with known codes, no duplicates, bounded; anything else is null. */
    Plan parse(String reply) {
        if (reply == null || reply.getBytes(StandardCharsets.UTF_8).length > MAX_REPLY_BYTES) return null;
        JsonNode root;
        try {
            root = mapper.readTree(reply.strip());
        } catch (RuntimeException e) {
            return null;
        }
        if (root == null || !root.isObject() || root.size() != 3) return null;
        JsonNode intent = root.get("intent");
        if (intent == null || !intent.isString()) return null;
        Intent i = ReviewVocabulary.parse(Intent.class, intent.asString());
        List<Check> checks = codes(Check.class, root.get("checks"), Check.values().length);
        List<NextStep> next = codes(NextStep.class, root.get("next"), 3);
        return i == null || checks == null || next == null ? null : new Plan(i, checks, next);
    }

    private static <E extends Enum<E>> List<E> codes(Class<E> type, JsonNode array, int max) {
        if (array == null || !array.isArray() || array.size() > max) return null;
        List<E> out = new ArrayList<>();
        for (JsonNode n : array) {
            E e = n.isString() ? ReviewVocabulary.parse(type, n.asString()) : null;
            if (e == null || out.contains(e)) return null;
            out.add(e);
        }
        return out;
    }

    /** The built-in emphasis and next steps for an intent, used with no provider and whenever its answer is not used. */
    static Plan rules(Intent intent) {
        return switch (intent) {
            case NET_CHANGE_CAUSE -> plan(intent, List.of(Check.NET_TOTALS, Check.CONTRIBUTORS, Check.SALARY, Check.OVERTIME, Check.DEDUCTIONS),
                    NextStep.TOP_CONTRIBUTOR, NextStep.DEDUCTIONS, NextStep.EVIDENCE);
            case TOP_CONTRIBUTOR -> plan(intent, List.of(Check.CONTRIBUTORS, Check.SALARY, Check.OVERTIME, Check.DEDUCTIONS),
                    NextStep.THAT_EMPLOYEE, NextStep.OVERTIME, NextStep.EVIDENCE);
            case EMPLOYEE_NET_CHANGE -> plan(intent, List.of(Check.NET_TOTALS, Check.SALARY, Check.OVERTIME, Check.LEAVE, Check.DEDUCTIONS, Check.PCB_INPUTS),
                    NextStep.OVERTIME, NextStep.LEAVE, NextStep.EVIDENCE);
            case DEDUCTION_CHANGE -> plan(intent, List.of(Check.DEDUCTIONS, Check.PCB_INPUTS, Check.STATUTORY_ROWS),
                    NextStep.EVIDENCE, NextStep.TOP_CONTRIBUTOR, NextStep.PREVIOUS_REVISION);
            case REVISION_DIFFERENCE -> plan(intent, List.of(Check.NET_TOTALS, Check.CONTRIBUTORS, Check.SALARY, Check.OVERTIME, Check.LEAVE, Check.DEDUCTIONS),
                    NextStep.EVIDENCE, NextStep.PREVIOUS_MONTH, NextStep.BLOCKED);
            case FACTOR_CHECK -> plan(intent, List.of(Check.SALARY, Check.OVERTIME, Check.LEAVE, Check.DEDUCTIONS),
                    NextStep.DEDUCTIONS, NextStep.EVIDENCE, NextStep.TOP_CONTRIBUTOR);
            case MISSING_EMPLOYEES -> plan(intent, List.of(Check.PRESENCE, Check.BLOCKED), NextStep.BLOCKED, NextStep.TOP_CONTRIBUTOR, NextStep.EVIDENCE);
            case BLOCKED_EMPLOYEES -> plan(intent, List.of(Check.BLOCKED, Check.PRESENCE), NextStep.MISSING, NextStep.TOP_CONTRIBUTOR, NextStep.EVIDENCE);
            case SHOW_EVIDENCE, CLARIFY -> plan(intent, List.of(Check.NET_TOTALS, Check.STATUTORY_ROWS, Check.PCB_INPUTS),
                    NextStep.TOP_CONTRIBUTOR, NextStep.DEDUCTIONS, NextStep.PREVIOUS_REVISION);
        };
    }

    private static Plan plan(Intent intent, List<Check> checks, NextStep... next) {
        return new Plan(intent, checks, List.of(next));
    }
}
