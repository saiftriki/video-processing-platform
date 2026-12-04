package com.videoplatform.worker.processing;

import com.videoplatform.contracts.grpc.jobcontrol.AttemptRef;
import com.videoplatform.contracts.grpc.jobcontrol.JobControlServiceGrpc;
import com.videoplatform.contracts.grpc.jobcontrol.JobResponse;
import com.videoplatform.contracts.grpc.jobcontrol.ProgressRequest;
import com.videoplatform.worker.grpc.JobControlClient;
import io.grpc.Context;
import io.grpc.Server;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.StreamObserver;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProgressReporterTest {
    @Test
    void expiresWhileHeartbeatIsBlocked() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        Server server = NettyServerBuilder.forPort(0).addService(new JobControlServiceGrpc.JobControlServiceImplBase() {
            @Override
            public void updateProgress(ProgressRequest request, StreamObserver<JobResponse> response) {
                entered.countDown();
            }
        }).build().start();
        Context.CancellableContext context = Context.current().withCancellation();
        AtomicBoolean cancelled = new AtomicBoolean();
        try (JobControlClient client = new JobControlClient("localhost", server.getPort(), 1048576, 5)) {
            Thread worker = new Thread(() -> {
                try (ProgressReporter reporter = new ProgressReporter(client, AttemptRef.getDefaultInstance(), 1, 100,
                        System.nanoTime(), context, Thread.currentThread())) {
                    try {
                        Thread.sleep(3000);
                    } catch (InterruptedException e) {
                        cancelled.set(reporter.isCancelled() && context.isCancelled());
                    }
                }
            });
            worker.start();
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            worker.join(3000);
            assertTrue(cancelled.get());
        } finally {
            context.cancel(null);
            server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        }
    }
}
