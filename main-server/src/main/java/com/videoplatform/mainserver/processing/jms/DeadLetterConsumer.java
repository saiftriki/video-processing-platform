package com.videoplatform.mainserver.processing.jms;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.videoplatform.mainserver.processing.JobManager;
import jakarta.jms.Connection;
import jakarta.jms.ConnectionFactory;
import jakarta.jms.JMSException;
import jakarta.jms.Message;
import jakarta.jms.MessageConsumer;
import jakarta.jms.Session;
import jakarta.jms.TextMessage;
import java.io.IOException;
import java.util.Objects;
import java.util.UUID;
import java.util.logging.Logger;

public final class DeadLetterConsumer implements AutoCloseable {
    private static final Logger LOGGER = Logger.getLogger(DeadLetterConsumer.class.getName());
    private final ConnectionFactory connectionFactory;
    private final String username;
    private final String password;
    private final String queueName;
    private final JobManager jobManager;
    private final long retryDelayMillis;
    private final ObjectMapper mapper = new ObjectMapper();
    private volatile boolean running;
    private volatile Connection connection;
    private Thread thread;

    public DeadLetterConsumer(ConnectionFactory connectionFactory, String username, String password,
                              String queueName, JobManager jobManager, long retryDelayMillis) {
        this.connectionFactory = Objects.requireNonNull(connectionFactory);
        this.username = username;
        this.password = password;
        if (queueName == null || queueName.isBlank() || retryDelayMillis <= 0) {
            throw new IllegalArgumentException("Invalid dead letter configuration");
        }
        this.queueName = queueName;
        this.jobManager = Objects.requireNonNull(jobManager);
        this.retryDelayMillis = retryDelayMillis;
    }

    public synchronized void start() {
        if (thread != null) {
            throw new IllegalStateException("Consumer already started");
        }
        running = true;
        thread = new Thread(this::run, "dead-letter-consumer");
        thread.start();
    }

    private void run() {
        while (running) {
            try (Connection current = username == null
                    ? connectionFactory.createConnection() : connectionFactory.createConnection(username, password);
                 Session session = current.createSession(true, Session.SESSION_TRANSACTED);
                 MessageConsumer consumer = session.createConsumer(session.createQueue(queueName))) {
                connection = current;
                current.start();
                while (running) {
                    Message message = consumer.receive(1000);
                    if (message != null) {
                        handle(session, message);
                    }
                }
            } catch (JMSException e) {
                if (running) {
                    LOGGER.warning("Dead letter connection failed");
                    pause();
                }
            } finally {
                connection = null;
            }
        }
    }

    private void handle(Session session, Message message) throws JMSException {
        try {
            String jobId = readJobId(message);
            if (jobId == null) {
                LOGGER.warning("Dead letter message has no valid job id");
            } else {
                jobManager.failExhaustedJob(jobId);
            }
            session.commit();
        } catch (IOException | IllegalStateException e) {
            LOGGER.warning("Dead letter resolution deferred");
            session.rollback();
            pause();
        }
    }

    private String readJobId(Message message) throws JMSException {
        if (!(message instanceof TextMessage text)) {
            return null;
        }
        try {
            JsonNode root = mapper.readTree(text.getText());
            JsonNode id = root == null ? null : root.get("jobId");
            if (id == null || !id.isTextual()) {
                return null;
            }
            String value = id.textValue();
            return UUID.fromString(value).toString().equals(value) ? value : null;
        } catch (JsonProcessingException | IllegalArgumentException e) {
            return null;
        }
    }

    private void pause() {
        try {
            Thread.sleep(retryDelayMillis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void close() throws JMSException, InterruptedException {
        Thread currentThread;
        Connection currentConnection;
        synchronized (this) {
            running = false;
            currentThread = thread;
            currentConnection = connection;
        }
        try {
            if (currentThread != null && currentThread != Thread.currentThread()) {
                currentThread.join(2000);
            }
            if (currentThread != null && currentThread.isAlive() && currentConnection != null) {
                currentConnection.close();
            }
        } finally {
            if (currentThread != null && currentThread != Thread.currentThread()) {
                if (currentThread.isAlive()) currentThread.interrupt();
                currentThread.join();
            }
        }
    }
}
