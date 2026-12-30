package com.support.agent.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = "app.refund.outbox.enabled=false")
@ActiveProfiles("local")
class BusinessNumberGeneratorTest {

    @Autowired
    private BusinessNumberGenerator generator;

    @Test
    void generatesUniqueNumbersFromDatabaseSequencesUnderConcurrency() throws Exception {
        int count = 64;
        ExecutorService executor = Executors.newFixedThreadPool(8);
        try {
            List<Future<String>> ticketFutures = new ArrayList<>();
            List<Future<String>> refundFutures = new ArrayList<>();
            List<Future<String>> approvalFutures = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                ticketFutures.add(executor.submit(generator::nextTicketNo));
                refundFutures.add(executor.submit(generator::nextRefundNo));
                approvalFutures.add(executor.submit(generator::nextApprovalNo));
            }
            List<String> tickets = collect(ticketFutures);
            List<String> refunds = collect(refundFutures);
            List<String> approvals = collect(approvalFutures);

            assertThat(tickets).hasSize(count).doesNotHaveDuplicates()
                    .allMatch(no -> no.matches("T\\d{8}-\\d{6,}"));
            assertThat(refunds).hasSize(count).doesNotHaveDuplicates()
                    .allMatch(no -> no.matches("R\\d{8}-\\d{6,}"));
            assertThat(approvals).hasSize(count).doesNotHaveDuplicates()
                    .allMatch(no -> no.matches("AP\\d{8}-\\d{6,}"));
        } finally {
            executor.shutdownNow();
            executor.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    private List<String> collect(List<Future<String>> futures) throws Exception {
        List<String> values = new ArrayList<>();
        for (Future<String> future : futures) {
            values.add(future.get(10, TimeUnit.SECONDS));
        }
        return values;
    }
}
