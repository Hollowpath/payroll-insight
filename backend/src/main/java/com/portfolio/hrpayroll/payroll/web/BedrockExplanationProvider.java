package com.portfolio.hrpayroll.payroll.web;

import com.portfolio.hrpayroll.payroll.web.ExplanationProvider.FailureCategory;
import com.portfolio.hrpayroll.payroll.web.ExplanationProvider.ProviderException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * An {@link ExplanationProvider} that asks a Bedrock model only to CHOOSE: which approved statement types apply and which evidence ids support
 * each. The model never writes the explanation: the server validates every id and type again ({@link PayslipExplanationService}), renders the
 * amounts and resolves the links. Every failure is a {@link ProviderException} with a fixed message (no request or response text), which the
 * service turns into the saved breakdown.
 *
 * <p>Bounds: one call is limited by an in-process deadline that holds even if the client hangs (the SDK has its own call timeout as well), by a
 * reply-size cap in UTF-8 bytes, by a strict reply shape, and by a limit on concurrent calls (a stuck call keeps its slot until it ends, so
 * stuck calls cannot pile up). Nothing about the request or the reply is logged here.
 */
public class BedrockExplanationProvider implements ExplanationProvider {
    static final String SYSTEM = "You help decide the order of the points in a monthly payslip explanation. You do not write an explanation and you are "
            + "given no amounts. The input lists the statement types that apply to this payslip and the fixed evidence ids each may cite. Choose the "
            + "types the reader most needs, most important first, using only the types and evidence ids in the input. Every choice must include its "
            + "headline evidence id: " + headlines() + ". Reply with JSON only, exactly in this shape, with no other text: "
            + "{\"choices\":[{\"type\":\"BASIC_PAY_DERIVATION\",\"evidenceIds\":[\"earn.basicPayable\"]}]}";
    static final String ACCEPTED_LABEL = "AI-assisted explanation — an Amazon Bedrock model chose which points to show first. "
            + "The wording, amounts and links come from your saved payslip, not from the model.";
    static final String FALLBACK_LABEL = "Saved breakdown — an Amazon Bedrock explanation was attempted but not used.";
    private static final int MAX_CHOICES = PayslipExplanationService.MAX_STATEMENTS;
    private static final int MAX_IDS = PayslipExplanationService.MAX_EVIDENCE_PER_STATEMENT;
    private static final int MAX_TEXT = 64;

    private static String headlines() {
        StringBuilder b = new StringBuilder();
        PayslipInsights.EVIDENCE.forEach((type, ids) -> b.append(b.length() == 0 ? "" : ", ").append(ids.get(0)).append(" for ").append(type));
        return b.toString();
    }

    private final BedrockExplanationClient client;
    private final long timeoutMillis;
    private final int maxResponseBytes;
    private final int maxOutputTokens;
    private final Semaphore slots;
    private final ExecutorService executor;
    private final JsonMapper mapper = new JsonMapper();

    public BedrockExplanationProvider(BedrockExplanationClient client, BedrockExplanationProperties p) {
        this(client, p, Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "explanation-bedrock");
            t.setDaemon(true);
            return t;
        }));
    }

    /** For tests: the executor is supplied, so a task can be held before any worker starts it. */
    BedrockExplanationProvider(BedrockExplanationClient client, BedrockExplanationProperties p, ExecutorService executor) {
        this.client = client;
        this.timeoutMillis = p.timeout().toMillis();
        this.maxResponseBytes = p.maxResponseBytes();
        this.maxOutputTokens = p.maxOutputTokens();
        this.slots = new Semaphore(Math.max(1, p.maxConcurrent()));
        this.executor = executor;
    }

    /** Free call slots right now (tests and diagnostics). */
    int availableSlots() {
        return slots.availablePermits();
    }

    /**
     * One call holding one slot. The slot is released exactly once, by whichever of two paths wins the state change: the body's {@code finally}
     * once a client call has STARTED (so a cancelled call that is still running keeps its slot until the client actually returns), or
     * {@link #done()} when the task was cancelled while still QUEUED (the body will never run, so nothing else would release the slot).
     */
    private final class Call extends FutureTask<String> {
        private static final int QUEUED = 0, RUNNING = 1, CANCELLED_BEFORE_START = 2;
        private final AtomicInteger state;

        Call(String user) {
            this(user, new AtomicInteger(QUEUED));
        }

        private Call(String user, AtomicInteger state) {
            super(() -> {
                if (!state.compareAndSet(QUEUED, RUNNING)) return null;          // cancelled before it started: done() has released the slot
                try {
                    return client.complete(SYSTEM, user, maxOutputTokens);
                } finally {
                    slots.release();                                             // only after the client has really exited
                }
            });
            this.state = state;
        }

        @Override
        protected void done() {
            if (state.compareAndSet(QUEUED, CANCELLED_BEFORE_START)) slots.release();
        }
    }

    @Override
    public String acceptedLabel() {
        return ACCEPTED_LABEL;
    }

    @Override
    public String fallbackLabel() {
        return FALLBACK_LABEL;
    }

    @Override
    public Suggestion suggest(Input input) throws ProviderException {
        String user = prompt(input);
        if (!slots.tryAcquire()) throw new ProviderException("provider busy");
        Call call = new Call(user);
        try {
            executor.execute(call);
        } catch (RuntimeException e) {
            call.cancel(false);                                                  // never started: done() releases the slot
            throw new ProviderException("provider unavailable");
        }
        String reply;
        try {
            reply = call.get(timeoutMillis, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            call.cancel(true);
            throw new ProviderException(FailureCategory.TIMEOUT);
        } catch (InterruptedException e) {
            call.cancel(true);
            Thread.currentThread().interrupt();
            throw new ProviderException("provider interrupted");
        } catch (ExecutionException e) {
            // The worker's failure crosses the thread boundary as a CATEGORY only: a fresh exception with fixed text, the cause dropped
            // (it could carry request or response text).
            Throwable cause = e.getCause();
            throw cause instanceof ProviderException pe ? new ProviderException(pe.category(), pe.detail())
                    : cause instanceof Exception || cause instanceof LinkageError ? BedrockFailureClassifier.toException(cause)
                    : new ProviderException(FailureCategory.UNCLASSIFIED);
        }
        if (reply == null || reply.isBlank()) throw new ProviderException(FailureCategory.INCOMPLETE_RESPONSE);
        if (reply.getBytes(StandardCharsets.UTF_8).length > maxResponseBytes) throw new ProviderException(FailureCategory.INCOMPLETE_RESPONSE);
        return parse(reply);
    }

    /** Only the month, the approved types and the evidence the service projected: nothing else is ever added. */
    private String prompt(Input input) throws ProviderException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("wageMonth", input.wageMonth());
        m.put("statementTypes", input.statementTypes().stream().sorted().toList());
        List<Map<String, String>> evidence = new ArrayList<>();
        for (Evidence e : input.evidence()) {
            Map<String, String> item = new LinkedHashMap<>();
            item.put("id", e.id());
            item.put("code", e.code());
            if (e.amount() != null) item.put("amount", e.amount());       // the explanation insights send ids only: no figure leaves the server
            evidence.add(item);
        }
        evidence.sort(Comparator.comparing(x -> x.get("id")));
        m.put("evidence", evidence);
        try {
            return mapper.writeValueAsString(m);
        } catch (RuntimeException e) {
            throw new ProviderException("request could not be built");
        }
    }

    /** Strict shape: {"choices":[{"type":str,"evidenceIds":[str,...]},...]}, nothing else. The server still validates the values afterwards. */
    private Suggestion parse(String reply) throws ProviderException {
        JsonNode root;
        try {
            root = mapper.readTree(reply.strip());
        } catch (RuntimeException e) {
            throw new ProviderException(FailureCategory.INVALID_JSON);                // the parser's message can quote the reply: never forwarded
        }
        if (root == null || !root.isObject() || root.size() != 1 || !root.has("choices") || !root.get("choices").isArray()) throw malformed();
        JsonNode choices = root.get("choices");
        if (choices.size() < 1 || choices.size() > MAX_CHOICES) throw malformed();
        List<Choice> out = new ArrayList<>();
        for (JsonNode c : choices) {
            if (!c.isObject() || c.size() != 2 || !c.has("type") || !c.has("evidenceIds")) throw malformed();
            JsonNode type = c.get("type"), ids = c.get("evidenceIds");
            if (!type.isString() || type.asString().length() > MAX_TEXT || !ids.isArray() || ids.size() < 1 || ids.size() > MAX_IDS) throw malformed();
            List<String> list = new ArrayList<>();
            for (JsonNode id : ids) {
                if (!id.isString() || id.asString().length() > MAX_TEXT) throw malformed();
                list.add(id.asString());
            }
            out.add(new Choice(type.asString(), List.copyOf(list)));
        }
        return new Suggestion(List.copyOf(out));
    }

    private static ProviderException malformed() {
        return new ProviderException(FailureCategory.INVALID_JSON);
    }

    /** For tests and shutdown: ends the worker threads. */
    public void shutdown() {
        executor.shutdownNow();
    }

    Set<String> approvedTypes() {
        return PayslipExplanationService.APPROVED.keySet();
    }
}
