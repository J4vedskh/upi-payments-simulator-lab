package com.javed.upi.payment.config;

import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.kafka.support.ProducerListener;

@Configuration(proxyBeanMethods = false)
@Profile("kafka")
public class PaymentKafkaLoggingConfiguration {
  private static final Logger LOGGER =
      LoggerFactory.getLogger(PaymentKafkaLoggingConfiguration.class);

  @Bean
  ProducerListener<Object, Object> paymentProducerListener() {
    return new ProducerListener<>() {
      @Override
      public void onError(
          ProducerRecord<Object, Object> record, RecordMetadata metadata, Exception exception) {
        LOGGER.error("Kafka payment event publication failed (failureType={})",
            exception.getClass().getSimpleName());
      }
    };
  }
}
