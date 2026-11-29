package com.banking.apigateway.controller;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeoutException;

import static org.springframework.cloud.gateway.support.ServerWebExchangeUtils.CIRCUITBREAKER_EXECUTION_EXCEPTION_ATTR;

/**
 * Target of every route's circuit breaker fallback. Answers with an RFC 9457 problem
 * body instead of a bare error page: 504 when the service was too slow, 503 when it
 * was unreachable, returned a gateway error, or its breaker is open.
 */
@RestController
public class FallbackController {

    public static final String PATH = "/__gateway/fallback";

    @RequestMapping(PATH + "/{routeId}")
    public ResponseEntity<Map<String, Object>> fallback(@PathVariable String routeId, ServerWebExchange exchange) {
        Throwable cause = exchange.getAttribute(CIRCUITBREAKER_EXECUTION_EXCEPTION_ATTR);
        boolean timedOut = isTimeout(cause);
        HttpStatus status = timedOut ? HttpStatus.GATEWAY_TIMEOUT : HttpStatus.SERVICE_UNAVAILABLE;

        Map<String, Object> problem = new LinkedHashMap<>();
        problem.put("type", "about:blank");
        problem.put("title", status.getReasonPhrase());
        problem.put("status", status.value());
        problem.put("code", timedOut ? "UPSTREAM_TIMEOUT" : "UPSTREAM_UNAVAILABLE");
        problem.put("detail", timedOut
                ? routeId + " did not respond in time"
                : routeId + " is unavailable, try again shortly");
        problem.put("route", routeId);

        var response = ResponseEntity.status(status).contentType(MediaType.APPLICATION_PROBLEM_JSON);
        if (!timedOut) {
            response.header("Retry-After", "5");
        }
        return response.body(problem);
    }

    private static boolean isTimeout(Throwable cause) {
        for (Throwable t = cause; t != null; t = t.getCause()) {
            if (t instanceof TimeoutException) {
                return true;
            }
            if (t instanceof org.springframework.web.server.ResponseStatusException rse
                    && rse.getStatusCode().value() == HttpStatus.GATEWAY_TIMEOUT.value()) {
                return true;
            }
        }
        return false;
    }
}
