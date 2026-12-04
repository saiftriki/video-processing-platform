package com.videoplatform.worker.jms;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.videoplatform.contracts.grpc.jobcontrol.JobControlServiceGrpc;
import com.videoplatform.contracts.grpc.jobcontrol.StartDecision;
import com.videoplatform.contracts.grpc.jobcontrol.StartJobRequest;
import com.videoplatform.contracts.grpc.jobcontrol.StartJobResponse;
import com.videoplatform.contracts.jms.JobMessage;
import com.videoplatform.contracts.jms.JobParameters;
import com.videoplatform.contracts.jms.JobType;
import com.videoplatform.worker.config.StorageConfig;
import com.videoplatform.worker.config.WorkerConfig;
import com.videoplatform.worker.grpc.JobControlClient;
import io.grpc.Server;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.StreamObserver;
import jakarta.jms.Connection;
import jakarta.jms.Session;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.apache.activemq.artemis.jms.client.ActiveMQConnectionFactory;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class JobConsumerTest {
    @Test
    void commitsAlreadyFinalizedDelivery() throws Exception {
        String url = System.getProperty("artemis.test.url");
        assumeTrue(url != null);
        String user = System.getProperty("artemis.test.user");
        String password = System.getProperty("artemis.test.password");
        String queue = "test." + UUID.randomUUID();
        CountDownLatch called = new CountDownLatch(1);
        Server server = NettyServerBuilder.forPort(0).addService(new JobControlServiceGrpc.JobControlServiceImplBase() {
            @Override public void startJob(StartJobRequest request, StreamObserver<StartJobResponse> observer) {
                observer.onNext(StartJobResponse.newBuilder().setDecision(StartDecision.ALREADY_FINALIZED).build());
                observer.onCompleted();
                called.countDown();
            }
        }).build().start();
        StorageConfig storage = new StorageConfig("localhost", server.getPort(), 2147483648L, 65536, 1048576, 5, 30);
        WorkerConfig config = new WorkerConfig("worker", Path.of("/tmp"), 1000, 30, 1, 2147483648L,
                "ffmpeg", "ffprobe", 4, url, queue, 0, "localhost", server.getPort(), storage);
        try (ActiveMQConnectionFactory factory = new ActiveMQConnectionFactory(url);
             JobControlClient control = new JobControlClient("localhost", server.getPort(), 1048576, 5);
             Connection producerConnection = factory.createConnection(user, password);
             Session session = producerConnection.createSession(false, Session.AUTO_ACKNOWLEDGE)) {
            JobMessage job = new JobMessage(UUID.randomUUID().toString(), UUID.randomUUID().toString(), JobType.ANALYZE_VIDEO, new JobParameters(null, null));
            try (var producer = session.createProducer(session.createQueue(queue))) {
                producer.send(session.createTextMessage(new ObjectMapper().writeValueAsString(job)));
            }
            try (JobConsumer consumer = new JobConsumer(config, factory, control, null, user, password)) {
                Thread worker = new Thread(consumer::run);
                worker.start();
                assertTrue(called.await(10, TimeUnit.SECONDS));
                Thread.sleep(300);
                consumer.close();
                worker.join(5000);
                assertFalse(worker.isAlive());
            }
            producerConnection.start();
            try (var check = session.createConsumer(session.createQueue(queue))) {
                assertTrue(check.receive(1000) == null);
            }
        } finally {
            server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        }
    }
}
