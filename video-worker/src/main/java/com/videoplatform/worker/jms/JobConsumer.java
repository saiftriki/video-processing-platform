package com.videoplatform.worker.jms;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.videoplatform.contracts.grpc.jobcontrol.StartDecision;
import com.videoplatform.contracts.grpc.jobcontrol.StartJobRequest;
import com.videoplatform.contracts.grpc.jobcontrol.StartJobResponse;
import com.videoplatform.contracts.jms.JobMessage;
import com.videoplatform.contracts.jms.JobType;
import com.videoplatform.worker.config.WorkerConfig;
import com.videoplatform.worker.grpc.JobControlClient;
import com.videoplatform.worker.processing.JobExecutor;
import io.grpc.StatusRuntimeException;
import jakarta.jms.Connection;
import jakarta.jms.ConnectionFactory;
import jakarta.jms.JMSException;
import jakarta.jms.Message;
import jakarta.jms.MessageConsumer;
import jakarta.jms.Session;
import jakarta.jms.TextMessage;
import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

public final class JobConsumer implements AutoCloseable {
    private static final Logger LOGGER = Logger.getLogger(JobConsumer.class.getName());
    private final ObjectMapper mapper = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    private final WorkerConfig config;
    private final ConnectionFactory factory;
    private final JobControlClient control;
    private final JobExecutor executor;
    private final String username;
    private final String password;
    private volatile boolean running = true;
    private volatile Thread thread;

    public JobConsumer(WorkerConfig config, ConnectionFactory factory, JobControlClient control,
                       JobExecutor executor, String username, String password) {
        this.config = config;
        this.factory = factory;
        this.control = control;
        this.executor = executor;
        this.username = username;
        this.password = password;
    }

    public void run() {
        thread = Thread.currentThread();
        while (running) {
            try (Connection connection = factory.createConnection(username, password);
                 Session session = connection.createSession(true, Session.SESSION_TRANSACTED);
                 MessageConsumer consumer = session.createConsumer(session.createQueue(config.queueName()))) {
                connection.start();
                while (running) {
                    Message message = consumer.receive(1000);
                    if (message != null) handle(session, message);
                }
            } catch (JMSException e) {
                if (running) {
                    LOGGER.warning("Worker connection failed");
                    pause(1000);
                }
            }
        }
    }

    private void handle(Session session, Message message) throws JMSException {
        boolean commit = false;
        try {
            if (!(message instanceof TextMessage text)) throw new IllegalArgumentException("Invalid message");
            JobMessage job = mapper.readValue(text.getText(), JobMessage.class);
            validate(job);
            int deliveryCount = message.getIntProperty("JMSXDeliveryCount");
            if (deliveryCount < 1) throw new IllegalArgumentException("Invalid delivery count");
            StartJobRequest request = StartJobRequest.newBuilder().setJobId(job.jobId())
                    .setWorkerId(config.workerId()).setDeliveryCount(deliveryCount).build();
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(config.busyWaitSeconds());
            while (running) {
                long started = System.nanoTime();
                StartJobResponse response = control.startJob(request);
                if (response.getDecision() == StartDecision.ALREADY_FINALIZED) {
                    commit = true;
                    break;
                }
                if (response.getDecision() == StartDecision.EXECUTE) {
                    commit = executor.execute(job, response, started);
                    break;
                }
                if (response.getDecision() != StartDecision.BUSY || System.nanoTime() - end >= 0) break;
                pause(1000);
            }
        } catch (IOException | IllegalArgumentException | StatusRuntimeException e) {
            LOGGER.warning("Job delivery could not be completed");
        }
        if (commit) session.commit();
        else session.rollback();
        if (running) Thread.interrupted();
    }

    private void validate(JobMessage job) {
        if (job == null || job.jobId() == null || job.videoId() == null || job.type() == null || job.parameters() == null) throw new IllegalArgumentException("Invalid job");
        if (!UUID.fromString(job.jobId()).toString().equals(job.jobId())
                || !UUID.fromString(job.videoId()).toString().equals(job.videoId())) throw new IllegalArgumentException("Invalid job id");
        Integer width = job.parameters().width();
        Integer height = job.parameters().height();
        if (job.type() == JobType.RESIZE) {
            if (width == null || height == null || width <= 0 || height <= 0 || width % 2 != 0 || height % 2 != 0) {
                throw new IllegalArgumentException("Invalid dimensions");
            }
        } else if (width != null || height != null) {
            throw new IllegalArgumentException("Unexpected parameters");
        }
    }

    private void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void close() {
        running = false;
        Thread current = thread;
        if (current != null) current.interrupt();
    }
}
