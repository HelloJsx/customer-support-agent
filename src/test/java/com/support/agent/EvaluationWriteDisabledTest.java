package com.support.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.support.agent.common.exception.BusinessException;
import com.support.agent.common.exception.ErrorCode;
import com.support.agent.evaluation.EvaluationService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "app.refund.outbox.enabled=false",
        "app.evaluation.write-enabled=false"
})
@ActiveProfiles("local")
class EvaluationWriteDisabledTest {

    @Autowired
    private EvaluationService evaluationService;

    @Test
    void writeModeEvaluationIsRejectedWhenDisabled() {
        assertThatThrownBy(() -> evaluationService.run())
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("write-enabled=false")
                .extracting(ex -> ((BusinessException) ex).errorCode())
                .isEqualTo(ErrorCode.FORBIDDEN);
    }
}
