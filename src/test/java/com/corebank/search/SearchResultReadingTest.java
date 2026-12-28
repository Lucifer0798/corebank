package com.corebank.search;

import static org.assertj.core.api.Assertions.assertThat;

import com.corebank.account.domain.EntryDirection;
import com.corebank.config.OpenSearchConfig;
import com.corebank.config.TestProperties;
import com.corebank.search.dto.TransactionSearchHit;
import com.corebank.transaction.domain.TransactionStatus;
import com.corebank.transaction.domain.TransactionType;
import com.corebank.transaction.messaging.TransactionPostedEvent;
import jakarta.json.stream.JsonGenerator;
import java.io.StringReader;
import java.io.StringWriter;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.opensearch.client.json.JsonpMapper;

/**
 * A transaction written to the search index can be read back by the client the app really builds.
 *
 * <p>The OpenSearch client reads dates only if jackson-datatype-jsr310 is on the classpath. It used
 * to arrive through another library, and the Boot 4.2 update silently dropped it: every transaction
 * search then answered 500, while customer search, which returns no dates, kept working.
 */
class SearchResultReadingTest {

    @Test
    @DisplayName("a transaction's search document reads back as a search hit, date included")
    void aTransactionDocumentReadsBack() throws Exception {
        Instant postedAt = Instant.parse("2026-04-01T10:00:00.123456Z");
        TransactionPostedEvent event = new TransactionPostedEvent(
                "TXN-20260401-AAAAAAAA", TransactionType.DEPOSIT, TransactionStatus.POSTED,
                new BigDecimal("250.00"), "INR", "Counter", postedAt,
                List.of(new TransactionPostedEvent.Leg("100100000001", EntryDirection.CREDIT,
                        new BigDecimal("250.00"), new BigDecimal("250.00"), "INR")),
                false);
        JsonpMapper mapper = new OpenSearchConfig().openSearchClient(TestProperties.defaults())
                ._transport().jsonpMapper();

        StringWriter json = new StringWriter();
        try (JsonGenerator generator = mapper.jsonProvider().createGenerator(json)) {
            mapper.serialize(TransactionSearchIndexer.documentFor(event), generator);
        }
        TransactionSearchHit hit = mapper.deserialize(
                mapper.jsonProvider().createParser(new StringReader(json.toString())), TransactionSearchHit.class);

        assertThat(hit.postedAt()).isEqualTo(postedAt);
        assertThat(hit.reference()).isEqualTo("TXN-20260401-AAAAAAAA");
        assertThat(hit.amount()).isEqualByComparingTo("250.00");
        assertThat(hit.status()).isEqualTo(TransactionStatus.POSTED);
        assertThat(hit.accountNumbers()).containsExactly("100100000001");
    }
}
