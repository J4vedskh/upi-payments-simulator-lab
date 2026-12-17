package com.javed.upi.ledger.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.javed.upi.events.PaymentEvent;
import com.javed.upi.events.PaymentStatus;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.opentelemetry.proto.collector.trace.v1.ExportTraceServiceRequest;
import io.opentelemetry.proto.trace.v1.Span;
import io.opentelemetry.proto.trace.v1.SpanFlags;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
    "spring.kafka.bootstrap-servers=${spring.embedded.kafka.brokers}",
    "spring.kafka.producer.key-serializer=org.apache.kafka.common.serialization.StringSerializer",
    "spring.kafka.producer.value-serializer=org.springframework.kafka.support.serializer.JsonSerializer",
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
  private static final String TRACE_PATH = "/v1/traces";
  private static final String PROTOBUF_MEDIA_TYPE = "application/x-protobuf";
  private static final CompletableFuture<TraceRequest> REQUEST = new CompletableFuture<>();
  private static HttpServer receiver;

  @Autowired
  private KafkaTemplate<String, PaymentEvent> producer;
  @Autowired
  private TransactionLedgerService ledger;
  @DynamicPropertySource
  static void useLoopbackTraceReceiver(DynamicPropertyRegistry registry) throws IOException {
    receiver = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    receiver.createContext(TRACE_PATH, KafkaLedgerTracingIntegrationTest::receiveTrace);
    receiver.start();
    registry.add("management.otlp.tracing.endpoint",
        () -> "http://127.0.0.1:" + receiver.getAddress().getPort() + TRACE_PATH);
  }

  @AfterAll
  static void stopTraceReceiver() {
    if (receiver != null) {
      receiver.stop(0);
    }
  }

  @Test
  void exportsTheConsumerSpanWithTheIncomingPaymentTrace() throws Exception {
    PaymentEvent payment = new PaymentEvent(
        "pay_traced", "alice@upi", "merchant@upi", new BigDecimal("249.50"), "INR",
        PaymentStatus.ACCEPTED, "APPROVED", "Synthetic ledger trace",
        Instant.parse("2026-05-27T10:00:00Z"));
    var record = new ProducerRecord<>("payment-events", 0, payment.paymentId(), payment);
    record.headers().add("traceparent",
        ("00-" + TRACE_ID + "-" + PARENT_SPAN_ID + "-01").getBytes(StandardCharsets.UTF_8));
    producer.send(record).get(15, TimeUnit.SECONDS);

    await().atMost(Duration.ofSeconds(25)).untilAsserted(() -> assertThat(ledger.all())
        .extracting(LedgerEntry::paymentId).containsExactly(payment.paymentId()));

    TraceRequest request = REQUEST.get(25, TimeUnit.SECONDS);
    assertThat(request.method()).isEqualTo("POST");
    assertThat(request.path()).isEqualTo(TRACE_PATH);
    assertThat(request.contentType()).isEqualTo(PROTOBUF_MEDIA_TYPE);
    var export = ExportTraceServiceRequest.parseFrom(request.body());
    assertThat(export.getResourceSpansList()).anySatisfy(resourceSpans -> {
      assertThat(resourceSpans.getResource().getAttributesList()).anySatisfy(attribute -> {
        assertThat(attribute.getKey()).isEqualTo("service.name");
        assertThat(attribute.getValue().getStringValue()).isEqualTo("transaction-ledger");
      });
      var spans = resourceSpans.getScopeSpansList().stream()
          .flatMap(scope -> scope.getSpansList().stream()).toList();
      assertThat(spans).anySatisfy(span -> {
        assertThat(span.getKind()).isEqualTo(Span.SpanKind.SPAN_KIND_CONSUMER);
        assertThat(HexFormat.of().formatHex(span.getTraceId().toByteArray())).isEqualTo(TRACE_ID);
        assertThat(HexFormat.of().formatHex(span.getParentSpanId().toByteArray()))
            .isEqualTo(PARENT_SPAN_ID);
        int remoteParentFlags = SpanFlags.SPAN_FLAGS_CONTEXT_HAS_IS_REMOTE_MASK.getNumber()
            | SpanFlags.SPAN_FLAGS_CONTEXT_IS_REMOTE_MASK.getNumber();
        assertThat(span.getFlags() & remoteParentFlags).isEqualTo(remoteParentFlags);
        assertThat(span.getAttributesList().toString())
            .doesNotContain(payment.paymentId(), payment.payerVpa(), payment.payeeVpa(), "249.5");
      });
    });
  }

  private static void receiveTrace(HttpExchange exchange) throws IOException {
    try (exchange) {
      TraceRequest request = new TraceRequest(
          exchange.getRequestMethod(),
          exchange.getRequestURI().getPath(),
          exchange.getRequestHeaders().getFirst("Content-Type"),
          exchange.getRequestBody().readAllBytes());
      exchange.getResponseHeaders().set("Content-Type", PROTOBUF_MEDIA_TYPE);
      // An empty protobuf body represents a successful ExportTraceServiceResponse.
      exchange.sendResponseHeaders(200, -1);
      REQUEST.complete(request);
    }
  }

  private record TraceRequest(String method, String path, String contentType, byte[] body) {}
}
