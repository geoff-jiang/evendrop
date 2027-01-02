package com.evendrop.payment;

import java.net.URI;
import java.util.List;
import java.util.function.Consumer;

import com.evendrop.EvendropProperties;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.Message;
import tools.jackson.databind.json.JsonMapper;

@Component
public class PaymentQueue {

    private static final Logger log = LoggerFactory.getLogger(PaymentQueue.class);

    private final SqsClient sqs;
    private final String queueUrl;
    private final JsonMapper json;

    PaymentQueue(EvendropProperties properties, JsonMapper json) {
        var config = properties.queue();
        var builder = SqsClient.builder();
        if (config.endpoint() != null && !config.endpoint().isBlank()) {
            builder.endpointOverride(URI.create(config.endpoint()));
        }
        this.sqs = builder.build();
        this.queueUrl = config.url();
        this.json = json;
    }

    public void send(PaymentMessage message) {
        sqs.sendMessage(r -> r.queueUrl(queueUrl).messageBody(json.writeValueAsString(message)));
    }

    /**
     * Waits up to 10 seconds for messages and handles them. A message is deleted only after it was
     * handled. If handling fails or this process dies, the queue delivers it again.
     */
    void receive(Consumer<PaymentMessage> handler) {
        List<Message> messages = sqs.receiveMessage(r -> r
                .queueUrl(queueUrl).maxNumberOfMessages(10).waitTimeSeconds(10)).messages();
        for (Message message : messages) {
            try {
                handler.accept(json.readValue(message.body(), PaymentMessage.class));
                sqs.deleteMessage(r -> r.queueUrl(queueUrl).receiptHandle(message.receiptHandle()));
            } catch (RuntimeException e) {
                log.warn("Will retry {}: {}", message.body(), e.toString());
            }
        }
    }

    @PreDestroy
    void close() {
        sqs.close();
    }
}
