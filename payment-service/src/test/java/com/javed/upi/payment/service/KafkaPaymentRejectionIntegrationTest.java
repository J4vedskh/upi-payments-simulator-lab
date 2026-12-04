package com.javed.upi.payment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.javed.upi.events.PaymentStatus;
import com.javed.upi.payment.api.PaymentRequest;
import com.javed.upi.payment.api.PaymentResponse;
import com.javed.upi.payment.observability.PaymentAcknowledgementMetrics;
import io.micrometer.core.instrument.MeterRegistry;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.Map;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.config.TopicConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.kafka.test.EmbeddedKafkaBroker;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest(properties = "spring.kafka.bootstrap-servers=${spring.embedded.kafka.brokers}")
@ActiveProfiles("kafka")
@EmbeddedKafka(
    kraft = true,
    brokerProperties = "auto.create.topics.enable=false",
    bootstrapServersProperty = "spring.embedded.kafka.brokers")
@DirtiesContext
@ExtendWith(OutputCaptureExtension.class)
class KafkaPaymentRejectionIntegrationTest {
  @Autowired
  private PaymentService payments;
  @Autowired
  private EmbeddedKafkaBroker broker;
  @Autowired
  private MeterRegistry meters;

  @Test
  void brokerRejectionKeepsTheFailureMetricAndOmitsPaymentDetailsFromLogs(CapturedOutput output) {
    // A Kafka record batch cannot fit within this test topic's size limit.
    broker.addTopics(new NewTopic("payment-events", 1, (short) 1)
        .configs(Map.of(TopicConfig.MAX_MESSAGE_BYTES_CONFIG, "32")));
    PaymentResponse response = payments.submit(
        new PaymentRequest("alice@upi", "merchant@upi", new BigDecimal("249.50"), "INR", "MOBILE"),
        null);
    assertThat(response.status()).isEqualTo(PaymentStatus.ACCEPTED);

    var failure = meters.get(PaymentAcknowledgementMetrics.METRIC_NAME)
        .tag("outcome", "failure").counter();
    var success = meters.get(PaymentAcknowledgementMetrics.METRIC_NAME)
        .tag("outcome", "success").counter();
    await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> {
      assertThat(failure.count()).isEqualTo(1.0);
      assertThat(output.getAll()).contains(
          "Kafka payment event publication failed (failureType=RecordTooLargeException)");
    });
    assertThat(success.count()).isZero();
    assertThat(output.getAll()).doesNotContain(
        response.paymentId(),
        "alice@upi",
        "merchant@upi",
        "The request included a message larger");
  }
}
