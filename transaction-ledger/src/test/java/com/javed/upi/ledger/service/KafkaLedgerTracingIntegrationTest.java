package com.javed.upi.ledger.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.javed.upi.events.PaymentEvent;
import com.javed.upi.events.PaymentStatus;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
    "spring.kafka.bootstrap-servers=${spring.embedded.kafka.brokers}",
    "spring.kafka.producer.key-serializer=org.apache.kafka.common.serialization.StringSerializer",
    "spring.kafka.producer.value-serializer=org.springframework.kafka.support.serializer.JsonSerializer",
    "management.otlp.tracing.export.enabled=false",
    "management.tracing.opentelemetry.export.schedule-delay=100ms"
})
@AutoConfigureObservability
@ActiveProfiles({"kafka", "tracing"})
@EmbeddedKafka(
    kraft = true, partitions = 1, topics = "payment-events",
    bootstrapServersProperty = "spring.embedded.kafka.brokers")
@DirtiesContext
class KafkaLedgerTracingIntegrationTest {
  private static final String TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736";
  private static final String PARENT_SPAN_ID = "00f067aa0ba902b7";

  @Autowired
  private KafkaTemplate<String, PaymentEvent> producer;
  @Autowired
  private TransactionLedgerService ledger;
  @Autowired
  private InMemorySpanExporter exporter;

  @Test
  void continuesTheIncomingPaymentTraceWhenTheLedgerConsumesTheRecord() throws Exception {
    PaymentEvent payment = new PaymentEvent(
        "pay_traced", "alice@upi", "merchant@upi", new BigDecimal("249.50"), "INR",
        PaymentStatus.ACCEPTED, "APPROVED", "Synthetic ledger trace",
        Instant.parse("2026-05-27T10:00:00Z"));
    var record = new ProducerRecord<>("payment-events", 0, payment.paymentId(), payment);
    record.headers().add("traceparent",
        ("00-" + TRACE_ID + "-" + PARENT_SPAN_ID + "-01").getBytes(StandardCharsets.UTF_8));
    producer.send(record).get(15, TimeUnit.SECONDS);

    await().atMost(Duration.ofSeconds(25)).untilAsserted(() -> {
      assertThat(ledger.all()).extracting(LedgerEntry::paymentId).containsExactly(payment.paymentId());
      assertThat(exporter.getFinishedSpanItems()).anySatisfy(span -> {
        assertThat(span.getKind()).isEqualTo(SpanKind.CONSUMER);
        assertThat(span.getTraceId()).isEqualTo(TRACE_ID);
        assertThat(span.getParentSpanId()).isEqualTo(PARENT_SPAN_ID);
        assertThat(span.getParentSpanContext().isRemote()).isTrue();
        assertThat(span.getAttributes().asMap().values().toString())
            .doesNotContain(payment.paymentId(), payment.payerVpa(), payment.payeeVpa(), "249.50");
      });
    });
  }

  @TestConfiguration(proxyBeanMethods = false)
  static class ExporterConfiguration {
    @Bean
    InMemorySpanExporter inMemorySpanExporter() {
      return InMemorySpanExporter.create();
    }
  }
}
