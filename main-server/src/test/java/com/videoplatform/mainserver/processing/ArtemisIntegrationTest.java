package com.videoplatform.mainserver.processing;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.videoplatform.contracts.jms.JobMessage;
import com.videoplatform.contracts.jms.JobParameters;
import com.videoplatform.contracts.jms.JobType;
import com.videoplatform.mainserver.processing.jms.JobPublisher;
import com.videoplatform.mainserver.processing.jms.DeadLetterConsumer;
import com.videoplatform.mainserver.config.StorageConfig;
import com.videoplatform.mainserver.storage.StorageClient;
import com.videoplatform.mainserver.db.DB;
import com.videoplatform.mainserver.db.JsonFileStore;
import com.videoplatform.mainserver.db.model.Dimensions;
import com.videoplatform.mainserver.db.model.Job;
import com.videoplatform.mainserver.db.model.ProcessingState;
import com.videoplatform.mainserver.db.model.ProcessingStatus;
import com.videoplatform.mainserver.db.model.User;
import com.videoplatform.mainserver.db.model.Video;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.io.TempDir;
import jakarta.jms.Connection;
import jakarta.jms.DeliveryMode;
import jakarta.jms.Message;
import jakarta.jms.Session;
import jakarta.jms.TextMessage;
import org.apache.activemq.artemis.jms.client.ActiveMQConnectionFactory;
import org.junit.jupiter.api.Test;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class ArtemisIntegrationTest {
    @TempDir Path directory;

    @Test
    void consumerFinalizesDeadLetterDurably() throws Exception {
        String url = System.getProperty("artemis.test.url");
        assumeTrue(url != null);
        String username = System.getProperty("artemis.test.user");
        String password = System.getProperty("artemis.test.password");
        String videoId = UUID.randomUUID().toString();
        String jobId = UUID.randomUUID().toString();
        JobParameters parameters = new JobParameters(null, null);
        JobMessage message = new JobMessage(jobId, videoId, JobType.EXTRACT_AUDIO, parameters);
        ProcessingState done = new ProcessingState(ProcessingStatus.COMPLETED, 100, null, null, null);
        ProcessingState queued = new ProcessingState(ProcessingStatus.QUEUED, 0, jobId, null, null);
        JsonFileStore store = new JsonFileStore(directory);
        store.save("users.json", List.of(new User(1, "User", "user", "hash")));
        store.save("sessions.json", List.of());
        store.save("videos.json", List.of(new Video(1, videoId, "clip", "mp4", 1, new Dimensions(1920, 1080), 10.0, true, done, queued, Map.of())));
        store.save("jobs.json", List.of(new Job(jobId, videoId, JobType.EXTRACT_AUDIO, parameters, ProcessingStatus.QUEUED, true, null, null, 0, null, Instant.now())));
        DB db = new DB(directory);
        try (ActiveMQConnectionFactory factory = new ActiveMQConnectionFactory(url);
             JobPublisher publisher = new JobPublisher(factory, username, password, "video.jobs.dlq");
             StorageClient storage = new StorageClient(new StorageConfig("127.0.0.1", 1, 2147483648L, 65536, 1048576, 1, 1))) {
            JobManager manager = new JobManager(db, publisher, storage, 1);
            try (DeadLetterConsumer consumer = new DeadLetterConsumer(factory, username, password, "video.jobs.dlq", manager, 100)) {
                consumer.start();
                publisher.publish(message);
                long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
                while (db.findJob(jobId).isPresent() && System.nanoTime() < deadline) Thread.sleep(50);
                assertEquals(ProcessingStatus.FAILED, db.findVideo(videoId).orElseThrow().extractedAudio().status());
                assertEquals(false, db.findJob(jobId).isPresent());
            }
            DB restarted = new DB(directory);
            assertEquals(ProcessingStatus.FAILED, restarted.findVideo(videoId).orElseThrow().extractedAudio().status());
            assertEquals(false, restarted.findJob(jobId).isPresent());
        }
    }
    @Test
    void persistentJobMovesToDeadLetterAfterThreeRollbacks() throws Exception {
        String url = System.getProperty("artemis.test.url");
        assumeTrue(url != null);
        String username = System.getProperty("artemis.test.user");
        String password = System.getProperty("artemis.test.password");
        JobMessage job = new JobMessage(UUID.randomUUID().toString(), UUID.randomUUID().toString(), JobType.EXTRACT_AUDIO, new JobParameters(null, null));
        try (ActiveMQConnectionFactory factory = new ActiveMQConnectionFactory(url);
             JobPublisher publisher = new JobPublisher(factory, username, password, "video.jobs");
             Connection connection = factory.createConnection(username, password);
             Session session = connection.createSession(true, Session.SESSION_TRANSACTED);
             var consumer = session.createConsumer(session.createQueue("video.jobs"));
             var dead = session.createConsumer(session.createQueue("video.jobs.dlq"))) {
            connection.start();
            publisher.publish(job);
            for (int attempt = 1; attempt <= 3; attempt++) {
                Message message = consumer.receive(5000);
                assertNotNull(message);
                assertEquals(DeliveryMode.PERSISTENT, message.getJMSDeliveryMode());
                assertEquals(attempt, message.getIntProperty("JMSXDeliveryCount"));
                assertEquals(job, new ObjectMapper().readValue(((TextMessage) message).getText(), JobMessage.class));
                session.rollback();
            }
            Message message = dead.receive(5000);
            assertNotNull(message);
            assertEquals(job, new ObjectMapper().readValue(((TextMessage) message).getText(), JobMessage.class));
            session.commit();
        }
    }
}
