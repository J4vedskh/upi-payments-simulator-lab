package com.javed.upi.payment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.javed.upi.events.PaymentEvent;
import com.javed.upi.events.PaymentStatus;
import com.javed.upi.payment.api.PaymentRequest;
import com.javed.upi.payment.api.PaymentResponse;
import com.javed.upi.payment.observability.PaymentAcknowledgementMetrics;
import io.micrometer.core.instrument.MeterRegistry;
import java.math.BigDecimal;
import java.time.Duration;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.kafka.support.serializer.JsonDeserializer;
import org.springframework.kafka.test.EmbeddedKafkaBroker;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.kafka.test.utils.KafkaTestUtils;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest(properties = "spring.kafka.bootstrap-servers=${spring.embedded.kafka.brokers}")
@ActiveProfiles("kafka")
@EmbeddedKafka(
    kraft = true,
    partitions = 1,
    topics = "payment-events",
    bootstrapServersProperty = "spring.embedded.kafka.brokers")
@DirtiesContext
class KafkaPaymentPublicationIntegrationTest {
  @Autowired
  private PaymentService payments;
  @Autowired
  private EmbeddedKafkaBroker broker;
  @Autowired
  private MeterRegistry meters;

  @Test
  void publishesTheSubmittedPaymentUsingTheLedgerEventFormat() {
    var success = meters.get(PaymentAcknowledgementMetrics.METRIC_NAME)
        .tag("outcome", "success").counter();
    var failure = meters.get(PaymentAcknowledgementMetrics.METRIC_NAME)
        .tag("outcome", "failure").counter();
    assertThat(success.count()).isZero();

    JsonDeserializer<PaymentEvent> eventDeserializer = new JsonDeserializer<>();
    eventDeserializer.addTrustedPackages("com.javed.upi.events");
    try (KafkaConsumer<String, PaymentEvent> consumer = new KafkaConsumer<>(
        KafkaTestUtils.consumerProps("publication-integration", "false", broker),
        new StringDeserializer(), eventDeserializer)) {
      broker.consumeFromAnEmbeddedTopic(consumer, "payment-events");
      PaymentResponse response = payments.submit(
          new PaymentRequest("alice@upi", "merchant@upi", new BigDecimal("249.50"), "INR", "MOBILE"),
          null);

      ConsumerRecord<String, PaymentEvent> record =
          KafkaTestUtils.getSingleRecord(consumer, "payment-events", Duration.ofSeconds(20));
      assertThat(response.status()).isEqualTo(PaymentStatus.ACCEPTED);
      assertThat(record.key()).isEqualTo(response.paymentId());
      assertThat(PaymentResponse.from(record.value())).isEqualTo(response);
      await().atMost(Duration.ofSeconds(10)).untilAsserted(
          () -> assertThat(success.count()).isEqualTo(1.0));
      assertThat(failure.count()).isZero();
    }
  }
}
