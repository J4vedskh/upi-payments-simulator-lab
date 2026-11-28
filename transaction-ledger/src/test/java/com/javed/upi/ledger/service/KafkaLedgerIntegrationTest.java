package com.javed.upi.ledger.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.javed.upi.events.PaymentEvent;
import com.javed.upi.events.PaymentStatus;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
    "spring.kafka.bootstrap-servers=${spring.embedded.kafka.brokers}",
    "spring.kafka.producer.key-serializer=org.apache.kafka.common.serialization.StringSerializer",
    "spring.kafka.producer.value-serializer=org.springframework.kafka.support.serializer.JsonSerializer"
})
@ActiveProfiles("kafka")
@EmbeddedKafka(
    kraft = true,
    partitions = 1,
    topics = "payment-events",
    bootstrapServersProperty = "spring.embedded.kafka.brokers")
@DirtiesContext
class KafkaLedgerIntegrationTest {
  @Autowired
  private KafkaTemplate<String, PaymentEvent> producer;
  @Autowired
  private TransactionLedgerService ledger;

  @Test
  void consumesPaymentEventsAndKeepsTheOriginalEntryOnReplay() throws Exception {
    PaymentEvent original = event("pay_first", PaymentStatus.ACCEPTED, "APPROVED");
    publish(original);

    await().atMost(Duration.ofSeconds(20)).untilAsserted(() ->
        assertThat(ledger.all()).extracting(LedgerEntry::paymentId).containsExactly("pay_first"));
    LedgerEntry firstEntry = ledger.find("pay_first");
    assertThat(firstEntry.status()).isEqualTo(PaymentStatus.ACCEPTED);
    assertThat(firstEntry.amount()).isEqualByComparingTo("249.50");

    publish(event("pay_first", PaymentStatus.REJECTED, "BLOCKED"));
    // This record follows the replay in the same partition.
    publish(event("pay_after_replay", PaymentStatus.ACCEPTED, "APPROVED"));

    await().atMost(Duration.ofSeconds(20)).untilAsserted(() ->
        assertThat(ledger.all()).extracting(LedgerEntry::paymentId)
            .containsExactlyInAnyOrder("pay_first", "pay_after_replay"));
    assertThat(ledger.find("pay_first")).isEqualTo(firstEntry);
  }

  private void publish(PaymentEvent event) throws Exception {
    producer.send("payment-events", 0, event.paymentId(), event).get(15, TimeUnit.SECONDS);
  }

  private static PaymentEvent event(String id, PaymentStatus status, String decisionCode) {
    return new PaymentEvent(
        id,
        "alice@upi",
        "merchant@upi",
        new BigDecimal("249.50"),
        "INR",
        status,
        decisionCode,
        "Synthetic ledger test event",
        Instant.parse("2026-05-27T10:00:00Z"));
  }
}
