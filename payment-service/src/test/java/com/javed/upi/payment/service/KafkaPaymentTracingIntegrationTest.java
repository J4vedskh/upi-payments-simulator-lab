package com.javed.upi.payment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.javed.upi.payment.api.PaymentRequest;
import com.javed.upi.payment.api.PaymentResponse;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.opentelemetry.proto.collector.trace.v1.ExportTraceServiceRequest;
import io.opentelemetry.proto.trace.v1.Span.SpanKind;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.kafka.test.EmbeddedKafkaBroker;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.kafka.test.utils.KafkaTestUtils;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest(properties = {
    "spring.kafka.bootstrap-servers=${spring.embedded.kafka.brokers}",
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
  private static final String TRACE_PATH = "/v1/traces";
  private static final String PROTOBUF_MEDIA_TYPE = "application/x-protobuf";
  private static final Queue<TraceExport> EXPORTS = new ConcurrentLinkedQueue<>();
  private static HttpServer receiver;

  @Autowired
  private PaymentService payments;
  @Autowired
  private EmbeddedKafkaBroker broker;
  @Autowired
  private Tracer tracer;

  @DynamicPropertySource
  static void useLoopbackTraceReceiver(DynamicPropertyRegistry registry) throws IOException {
    receiver = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    receiver.createContext(TRACE_PATH, KafkaPaymentTracingIntegrationTest::receiveTrace);
    receiver.start();
    String endpoint = "http://127.0.0.1:" + receiver.getAddress().getPort() + TRACE_PATH;
    registry.add("UPI_OTLP_TRACES_ENDPOINT", () -> endpoint);
  }

  @AfterAll
  static void stopTraceReceiver() {
    if (receiver != null) {
      receiver.stop(0);
    }
  }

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
      await().atMost(Duration.ofSeconds(25)).untilAsserted(() ->
          assertThat(EXPORTS).anySatisfy(export ->
              assertProducerExport(export, parent, traceparent, payment.paymentId())));
    } finally {
      parent.end();
    }
  }

  private void assertProducerExport(TraceExport export, Span parent, String traceparent, String paymentId) {
    assertThat(export.method()).isEqualTo("POST");
    assertThat(export.path()).isEqualTo(TRACE_PATH);
    assertThat(export.contentType()).isEqualTo(PROTOBUF_MEDIA_TYPE);
    var spans = export.payload().getResourceSpansList().stream()
        .filter(resource -> resource.getResource().getAttributesList().stream().anyMatch(attribute ->
            attribute.getKey().equals("service.name")
                && attribute.getValue().getStringValue().equals("payment-service")))
        .flatMap(resource -> resource.getScopeSpansList().stream())
        .flatMap(scope -> scope.getSpansList().stream())
        .toList();
    var hex = HexFormat.of();
    assertThat(spans).anySatisfy(span -> {
      assertThat(span.getKind()).isEqualTo(SpanKind.SPAN_KIND_PRODUCER);
      assertThat(hex.formatHex(span.getParentSpanId().toByteArray())).isEqualTo(parent.context().spanId());
      String traceId = hex.formatHex(span.getTraceId().toByteArray());
      assertThat(traceId).isEqualTo(parent.context().traceId());
      String spanId = hex.formatHex(span.getSpanId().toByteArray());
      assertThat(traceparent).isEqualTo("00-" + traceId + "-" + spanId + "-01");
      assertThat(span.getAttributesList().toString())
          .doesNotContain(paymentId, "alice@upi", "merchant@upi", "249.5");
    });
  }

  private static void receiveTrace(HttpExchange exchange) throws IOException {
    try (exchange) {
      TraceExport export = new TraceExport(
          exchange.getRequestMethod(),
          exchange.getRequestURI().getPath(),
          exchange.getRequestHeaders().getFirst("Content-Type"),
          ExportTraceServiceRequest.parseFrom(exchange.getRequestBody()));
      exchange.getResponseHeaders().set("Content-Type", PROTOBUF_MEDIA_TYPE);
      // An empty protobuf body represents a successful ExportTraceServiceResponse.
      exchange.sendResponseHeaders(200, -1);
      EXPORTS.add(export);
    }
  }

  private record TraceExport(String method, String path, String contentType, ExportTraceServiceRequest payload) {}
}
