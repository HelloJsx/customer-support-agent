package com.support.agent.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.support.agent.model.dto.audit.OperationLogView;
import com.support.agent.model.entity.OperationLog;
import com.support.agent.repository.OperationLogRepository;
import com.support.agent.security.AuthPrincipal;
import java.util.LinkedHashMap;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

/**
 * Records durable operation audit logs with actor and request trace id.
 */
@Service
@RequiredArgsConstructor
public class OperationLogService {

    private static final Logger log = LoggerFactory.getLogger(OperationLogService.class);
    private static final String TRACE_ID = "traceId";

    private final OperationLogRepository operationLogRepository;
    private final ObjectMapper objectMapper;

    @Transactional
    public void record(String action, String resourceType, String resourceId, String summary,
                       Map<String, Object> detail) {
        AuthPrincipal principal = currentPrincipal();
        OperationLog entry = new OperationLog();
        entry.setActor(principal == null ? "system" : principal.name());
        entry.setActorType(principal == null ? "SYSTEM" : principal.clientType().name());
        entry.setAction(action);
        entry.setResourceType(resourceType);
        entry.setResourceId(resourceId);
        entry.setSummary(truncate(summary, 512));
        entry.setDetail(writeDetail(detail));
        entry.setTraceId(MDC.get(TRACE_ID));
        operationLogRepository.save(entry);
    }

    @Transactional
    public void record(String action, String resourceType, String resourceId, String summary) {
        record(action, resourceType, resourceId, summary, null);
    }

    @Transactional(readOnly = true)
    public Page<OperationLogView> list(String action, String resourceType, Pageable pageable) {
        String normalizedAction = normalize(action);
        String normalizedResourceType = normalize(resourceType);
        Page<OperationLog> page;
        if (normalizedAction != null && normalizedResourceType != null) {
            page = operationLogRepository.findByActionAndResourceTypeOrderByCreatedAtDesc(
                    normalizedAction, normalizedResourceType, pageable);
        } else if (normalizedAction != null) {
            page = operationLogRepository.findByActionOrderByCreatedAtDesc(normalizedAction, pageable);
        } else if (normalizedResourceType != null) {
            page = operationLogRepository.findByResourceTypeOrderByCreatedAtDesc(
                    normalizedResourceType, pageable);
        } else {
            page = operationLogRepository.findAllByOrderByCreatedAtDesc(pageable);
        }
        return page.map(OperationLogView::from);
    }

    public static Map<String, Object> detail(Object... keyValues) {
        Map<String, Object> detail = new LinkedHashMap<>();
        for (int i = 0; i + 1 < keyValues.length; i += 2) {
            String key = keyValues[i] == null ? null : String.valueOf(keyValues[i]);
            if (key != null) {
                detail.put(key, keyValues[i + 1]);
            }
        }
        return detail;
    }

    private AuthPrincipal currentPrincipal() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null && authentication.getPrincipal() instanceof AuthPrincipal principal) {
            return principal;
        }
        return null;
    }

    private String writeDetail(Map<String, Object> detail) {
        if (detail == null || detail.isEmpty()) {
            return "{}";
        }
        try {
            return objectMapper.writeValueAsString(detail);
        } catch (JsonProcessingException ex) {
            log.warn("Failed to serialize operation log detail", ex);
            return "{}";
        }
    }

    private String normalize(String value) {
        return StringUtils.hasText(value) ? value.trim().toUpperCase() : null;
    }

    private String truncate(String value, int maxLength) {
        if (value == null) {
            return null;
        }
        return value.length() <= maxLength ? value : value.substring(0, maxLength);
    }
}
