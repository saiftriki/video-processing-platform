package com.videoplatform.worker.processing;

import com.videoplatform.contracts.grpc.jobcontrol.AttemptRef;
import com.videoplatform.contracts.grpc.jobcontrol.ProgressRequest;
import com.videoplatform.worker.grpc.JobControlClient;
import io.grpc.Context;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

public final class ProgressReporter implements AutoCloseable {
    private final JobControlClient client;
    private final AttemptRef attempt;
    private final long leaseNanos;
    private final long marginNanos;
    private final Context.CancellableContext context;
    private final Thread jobThread;
    private final ScheduledExecutorService heartbeat = Executors.newSingleThreadScheduledExecutor();
    private final ScheduledExecutorService watchdog = Executors.newSingleThreadScheduledExecutor();
    private final AtomicInteger progress = new AtomicInteger();
    private final AtomicLong expires = new AtomicLong();
    private final AtomicBoolean cancelled = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();

    public ProgressReporter(JobControlClient client, AttemptRef attempt, int leaseSeconds, long intervalMillis,
                            long authorizationStartNanos, Context.CancellableContext context, Thread jobThread) {
        if (leaseSeconds < 1 || intervalMillis < 1) throw new IllegalArgumentException("Invalid lease configuration");
        this.client = client;
        this.attempt = attempt;
        this.leaseNanos = TimeUnit.SECONDS.toNanos(leaseSeconds);
        this.marginNanos = Math.min(TimeUnit.SECONDS.toNanos(2), leaseNanos / 4);
        this.context = context;
        this.jobThread = jobThread;
        expires.set(authorizationStartNanos + leaseNanos - marginNanos);
        heartbeat.scheduleWithFixedDelay(this::sendHeartbeat, 0, intervalMillis, TimeUnit.MILLISECONDS);
        watchdog.scheduleWithFixedDelay(this::checkExpiry, 0, Math.min(100, intervalMillis), TimeUnit.MILLISECONDS);
    }

    public void setProgress(int value) {
        progress.accumulateAndGet(Math.max(0, Math.min(99, value)), Math::max);
    }

    public boolean isCancelled() {
        return cancelled.get();
    }

    public synchronized boolean sendHeartbeat() {
        if (cancelled.get() || closed.get()) return false;
        long started = System.nanoTime();
        try {
            boolean accepted = client.updateProgress(ProgressRequest.newBuilder().setAttempt(attempt)
                    .setProgress(progress.get()).build()).getAccepted();
            if (!accepted) {
                cancel();
                return false;
            }
            if (started - expires.get() >= 0 || cancelled.get()) {
                cancel();
                return false;
            }
            expires.set(started + leaseNanos - marginNanos);
            return true;
        } catch (StatusRuntimeException e) {
            Status.Code code = e.getStatus().getCode();
            if (code == Status.Code.FAILED_PRECONDITION || code == Status.Code.NOT_FOUND
                    || code == Status.Code.INVALID_ARGUMENT || code == Status.Code.PERMISSION_DENIED) cancel();
            return false;
        }
    }

    private void checkExpiry() {
        if (!closed.get() && System.nanoTime() - expires.get() >= 0) cancel();
    }

    private void cancel() {
        if (!closed.get() && cancelled.compareAndSet(false, true)) {
            context.cancel(null);
            jobThread.interrupt();
        }
    }

    @Override
    public void close() {
        closed.set(true);
        heartbeat.shutdownNow();
        watchdog.shutdownNow();
    }
}
