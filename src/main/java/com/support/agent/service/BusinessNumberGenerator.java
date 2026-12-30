package com.support.agent.service;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Generates collision-free business numbers (ticket / refund / approval) from database
 * sequences. Sequence values are global per number type and never rolled back, so concurrent
 * instances can allocate numbers without check-then-insert races against unique constraints.
 */
@Component
@RequiredArgsConstructor
public class BusinessNumberGenerator {

    private static final DateTimeFormatter NO_DATE = DateTimeFormatter.ofPattern("yyyyMMdd");

    private final JdbcTemplate jdbcTemplate;

    public String nextTicketNo() {
        return nextNo("T", "ticket_no_seq");
    }

    public String nextRefundNo() {
        return nextNo("R", "refund_no_seq");
    }

    public String nextApprovalNo() {
        return nextNo("AP", "approval_no_seq");
    }

    private String nextNo(String prefix, String sequenceName) {
        Long value = jdbcTemplate.queryForObject("select nextval('" + sequenceName + "')", Long.class);
        long number = value == null ? 1L : value;
        return prefix + LocalDate.now().format(NO_DATE) + "-" + String.format(Locale.ROOT, "%06d", number);
    }
}
