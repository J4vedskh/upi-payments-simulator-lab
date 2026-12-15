package com.javed.upi.payment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.javed.upi.payment.api.PaymentRequest;
import com.javed.upi.payment.api.PaymentResponse;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.data.SpanData;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.kafka.test.EmbeddedKafkaBroker;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.kafka.test.utils.KafkaTestUtils;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest(properties = {
    "spring.kafka.bootstrap-servers=${spring.embedded.kafka.brokers}",
    "management.otlp.tracing.export.enabled=false",
    "management.tracing.sampling.probability=1.0",
    "management.tracing.opentelemetry.export.schedule-delay=100ms"
})
@AutoConfigureObservability
@ActiveProfiles({"kafka", "tracing"})
@EmbeddedKafka(
    kraft = true, partitions = 1, topics = "payment-events",
    bootstrapServersProperty = "spring.embedded.kafka.brokers")
@DirtiesContext
class KafkaPaymentTracingIntegrationTest {
  @Autowired
  private PaymentService payments;
  @Autowired
  private EmbeddedKafkaBroker broker;
  @Autowired
  private Tracer tracer;
  @Autowired
  private InMemorySpanExporter exporter;

  @Test
  void propagatesThePaymentTraceInKafkaAndExportsTheProducerSpan() {
    Span parent = tracer.nextSpan().name("test-payment-request").start();
    try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(
        KafkaTestUtils.consumerProps("tracing-integration", "false", broker),
        new StringDeserializer(), new StringDeserializer())) {
      broker.consumeFromAnEmbeddedTopic(consumer, "payment-events");
      PaymentResponse payment;
      try (Tracer.SpanInScope ignored = tracer.withSpan(parent)) {
        payment = payments.submit(
            new PaymentRequest("alice@upi", "merchant@upi", new BigDecimal("249.50"), "INR", "MOBILE"),
            null);
      }

      var record = KafkaTestUtils.getSingleRecord(consumer, "payment-events", Duration.ofSeconds(20));
      assertThat(record.key()).isEqualTo(payment.paymentId());
      var traceHeader = record.headers().lastHeader("traceparent");
      assertThat(traceHeader).isNotNull();
      String traceparent = new String(traceHeader.value(), StandardCharsets.UTF_8);
      await().atMost(Duration.ofSeconds(15)).untilAsserted(() ->
          assertThat(exporter.getFinishedSpanItems()).anySatisfy(span ->
              assertProducerSpan(span, parent, traceparent, payment.paymentId())));
    } finally {
      parent.end();
    }
  }

  private void assertProducerSpan(SpanData span, Span parent, String traceparent, String paymentId) {
    assertThat(span.getKind()).isEqualTo(SpanKind.PRODUCER);
    assertThat(span.getParentSpanId()).isEqualTo(parent.context().spanId());
    assertThat(span.getTraceId()).isEqualTo(parent.context().traceId());
    assertThat(traceparent).isEqualTo("00-" + span.getTraceId() + "-" + span.getSpanId() + "-01");
    assertThat(span.getAttributes().asMap().values().toString())
        .doesNotContain(paymentId, "alice@upi", "merchant@upi", "249.50");
  }

  @TestConfiguration(proxyBeanMethods = false)
  static class ExporterConfiguration {
    @Bean
    InMemorySpanExporter inMemorySpanExporter() {
      return InMemorySpanExporter.create();
    }
  }
}
