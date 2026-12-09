package com.portfolio.hrpayroll.payroll.web;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

/**
 * A daemon thread of its own for one SQS duty (the relay or the consumer). It deliberately does not use the application's shared scheduler:
 * a long poll or a slow send must never delay the payslip document worker or any other scheduled job. A failing step backs off (up to a
 * minute) and the thread keeps going; {@code onStart} runs on the starting thread, so a broken queue stops startup.
 */
class ExplanationLoop implements SmartLifecycle {
    private static final Logger log = LoggerFactory.getLogger(ExplanationLoop.class);

    /** One unit of work; returns how many milliseconds to pause before the next one. */
    interface Step {
        long run() throws Exception;
    }

    private final String name;
    private final Step step;
    private final Runnable onStart;
    private volatile boolean running;
    private Thread thread;

    ExplanationLoop(String name, Step step, Runnable onStart) {
        this.name = name;
        this.step = step;
        this.onStart = onStart;
    }

    @Override
    public synchronized void start() {
        if (running) return;
        onStart.run();
        running = true;
        thread = new Thread(this::loop, name);
        thread.setDaemon(true);
        thread.start();
    }

    private void loop() {
        int failures = 0;
        while (running) {
            long pause;
            try {
                pause = step.run();
                failures = 0;
            } catch (InterruptedException e) {
                return;
            } catch (Exception e) {
                failures++;
                pause = Math.min(1000L << Math.min(failures, 6), 60_000L);
                log.warn("{} failed ({}); retrying in {} ms.", name, e.getClass().getSimpleName(), pause);
            }
            try {
                if (pause > 0) Thread.sleep(pause);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    @Override
    public synchronized void stop() {
        running = false;
        if (thread != null) {
            thread.interrupt();
            try {
                thread.join(3000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }
}
