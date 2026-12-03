package com.videoplatform.mainserver.processing.jms;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.videoplatform.contracts.jms.JobMessage;
import jakarta.jms.Connection;
import jakarta.jms.ConnectionFactory;
import jakarta.jms.DeliveryMode;
import jakarta.jms.JMSException;
import jakarta.jms.MessageProducer;
import jakarta.jms.Queue;
import jakarta.jms.Session;
import java.io.IOException;
import java.util.Objects;

public final class JobPublisher implements AutoCloseable {
    private final ConnectionFactory connectionFactory;
    private final String username;
    private final String password;
    private final String queueName;
    private final ObjectMapper mapper = new ObjectMapper();
    private boolean closed;

    public JobPublisher(ConnectionFactory connectionFactory, String username, String password, String queueName) {
        this.connectionFactory = Objects.requireNonNull(connectionFactory);
        this.username = username;
        this.password = password;
        if (queueName == null || queueName.isBlank()) {
            throw new IllegalArgumentException("Queue name is required");
        }
        this.queueName = queueName;
    }

    public synchronized void publish(JobMessage message) throws IOException, JMSException {
        if (closed) {
            throw new IllegalStateException("Publisher is closed");
        }
        String json = mapper.writeValueAsString(Objects.requireNonNull(message));
        try (Connection connection = username == null
                ? connectionFactory.createConnection() : connectionFactory.createConnection(username, password);
             Session session = connection.createSession(true, Session.SESSION_TRANSACTED)) {
            Queue queue = session.createQueue(queueName);
            try (MessageProducer producer = session.createProducer(queue)) {
                producer.setDeliveryMode(DeliveryMode.PERSISTENT);
                producer.send(session.createTextMessage(json));
                session.commit();
            }
        }
    }

    @Override
    public synchronized void close() {
        closed = true;
    }
}
