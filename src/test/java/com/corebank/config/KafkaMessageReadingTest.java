package com.corebank.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.corebank.customer.domain.CustomerStatus;
import com.corebank.customer.domain.KycStatus;
import com.corebank.customer.messaging.CustomerChangedEvent;
import com.corebank.transaction.domain.TransactionStatus;
import com.corebank.transaction.messaging.TransactionPostedEvent;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.apache.kafka.common.serialization.Deserializer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.kafka.autoconfigure.KafkaProperties;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.support.KafkaUtils;

/**
 * What the listeners make of the bytes on a topic. A message can wait in Kafka across an upgrade,
 * so the messages here are written out as text, in every shape that has been sent, rather than
 * produced by the classes that would read them back.
 */
class KafkaMessageReadingTest {

    private static final String LEG = """
            {"accountNumber":"100000000001","direction":"CREDIT","amount":500.00,"balanceAfter":1500.50%s}""";

    private final KafkaConsumerConfig config = new KafkaConsumerConfig();
    private final Deserializer<TransactionPostedEvent> transactions =
            valueReader(config.transactionConsumerFactory(new KafkaProperties()));
    private final Deserializer<CustomerChangedEvent> customers =
            valueReader(config.customerConsumerFactory(new KafkaProperties()));

    @Test
    @DisplayName("reads a transaction as it is sent today")
    void readsACurrentTransaction() {
        TransactionPostedEvent event = read(transactions, new RecordHeaders(), """
                {"reference":"TXN1","type":"DEPOSIT","status":"REVERSED","amount":500.00,"currency":"INR",
                 "description":"café ₹","postedAt":"2026-12-10T10:15:30.123456Z","legs":[%s],"replayed":true}"""
                .formatted(LEG.formatted(",\"currency\":\"USD\"")));

        assertThat(event.reference()).isEqualTo("TXN1");
        assertThat(event.status()).isEqualTo(TransactionStatus.REVERSED);
        assertThat(event.amount()).isEqualTo(new BigDecimal("500.00"));
        assertThat(event.description()).isEqualTo("café ₹");
        assertThat(event.postedAt()).isEqualTo(Instant.parse("2026-12-10T10:15:30.123456Z"));
        assertThat(event.legs()).singleElement().satisfies(leg -> {
            assertThat(leg.balanceAfter()).isEqualTo(new BigDecimal("1500.50"));
            assertThat(leg.currency()).isEqualTo("USD");
        });
        assertThat(event.wasReplayed()).isTrue();
    }

    @Test
    @DisplayName("reads a transaction from before status, leg currency and replayed existed")
    void readsAnOldTransaction() {
        TransactionPostedEvent event = read(transactions, new RecordHeaders(), """
                {"reference":"TXN1","type":"DEPOSIT","amount":500.00,"currency":"INR","description":null,
                 "postedAt":"2026-09-17T10:15:30Z","legs":[%s]}""".formatted(LEG.formatted("")));

        assertThat(event.statusOrPosted()).isEqualTo(TransactionStatus.POSTED);
        assertThat(event.wasReplayed()).isFalse();
        assertThat(event.legs()).singleElement().satisfies(leg -> assertThat(leg.currency()).isNull());
    }

    @Test
    @DisplayName("ignores a field it does not know, so a newer version's messages can still be read")
    void ignoresUnknownFields() {
        TransactionPostedEvent event = read(transactions, new RecordHeaders(), """
                {"reference":"TXN1","addedLater":{"a":[1]},"legs":[]}""");

        assertThat(event.reference()).isEqualTo("TXN1");
    }

    @Test
    @DisplayName("reads a message carrying the type header the first producer sent")
    void readsAMessageWithATypeHeader() {
        RecordHeaders headers = new RecordHeaders();
        headers.add("__TypeId__", TransactionPostedEvent.class.getName().getBytes(StandardCharsets.UTF_8));

        assertThat(read(transactions, headers, "{\"reference\":\"TXN1\",\"legs\":[]}").reference()).isEqualTo("TXN1");
    }

    @Test
    @DisplayName("reads a customer change")
    void readsACustomer() {
        CustomerChangedEvent event = read(customers, new RecordHeaders(), """
                {"id":"7d9f3c1e-0000-4000-8000-000000000001","customerNumber":"CUST1","firstName":"Asha","lastName":"Rao",
                 "email":"asha@example.com","phone":null,"kycStatus":"VERIFIED","status":"ACTIVE",
                 "changedAt":"2026-12-15T08:00:00Z"}""");

        assertThat(event).isEqualTo(new CustomerChangedEvent(UUID.fromString("7d9f3c1e-0000-4000-8000-000000000001"),
                "CUST1", "Asha", "Rao", "asha@example.com", null, KycStatus.VERIFIED, CustomerStatus.ACTIVE,
                Instant.parse("2026-12-15T08:00:00Z")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"not json", "{\"reference\":", "{\"type\":\"NO_SUCH_TYPE\"}", "[]",
            "{\"reference\":\"TXN1\"} and more"})
    @DisplayName("hands on a message it cannot read as a failed record, not an exception on poll")
    void marksWhatItCannotRead(String payload) {
        RecordHeaders headers = new RecordHeaders();

        assertThat(transactions.deserialize("t", headers, payload.getBytes(StandardCharsets.UTF_8))).isNull();
        assertThat(headers.lastHeader(KafkaUtils.VALUE_DESERIALIZER_EXCEPTION_HEADER)).isNotNull();
    }

    private static <T> T read(Deserializer<T> reader, RecordHeaders headers, String json) {
        T event = reader.deserialize("t", headers, json.getBytes(StandardCharsets.UTF_8));
        assertThat(event).as(json).isNotNull();
        return event;
    }

    private static <T> Deserializer<T> valueReader(ConsumerFactory<String, T> factory) {
        return ((DefaultKafkaConsumerFactory<String, T>) factory).getValueDeserializer();
    }
}
