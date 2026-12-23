package com.elepay.common;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.MissingRequestHeaderException;

class ApiExceptionHandlerOrderTest {

    @Test
    void runsAtHighestPrecedenceAheadOfDefaultProblemDetailsHandler() {
        Order order = ApiExceptionHandler.class.getAnnotation(Order.class);
        assertThat(order).isNotNull();
        assertThat(order.value()).isEqualTo(Ordered.HIGHEST_PRECEDENCE);
    }

    @Test
    void missingHeaderBindingIncludesStructuredErrorCode() throws Exception {
        var handler = new ApiExceptionHandler(null);
        var param = new org.springframework.core.MethodParameter(
                ApiExceptionHandlerOrderTest.class.getDeclaredMethod("sample", String.class), 0);
        ProblemDetail problem = handler.missingBinding(new MissingRequestHeaderException("Idempotency-Key", param));
        assertThat(problem.getStatus()).isEqualTo(400);
        assertThat(problem.getProperties()).containsEntry("code", "missing_parameter");
    }

    @SuppressWarnings("unused")
    private void sample(String key) {}
}
