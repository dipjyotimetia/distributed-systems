package com.banking.transactionsservice.config;

import io.grpc.ClientInterceptor;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.instrumentation.grpc.v1_6.GrpcTelemetry;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.grpc.client.GlobalClientInterceptor;

/**
 * gRPC tracing. The OpenTelemetry Spring starter does not instrument gRPC, so without this the
 * ledger and fraud calls carried no {@code traceparent} and their server spans started new traces.
 */
@Configuration
public class GrpcTracingConfig {

    @Bean
    public GrpcTelemetry grpcTelemetry(OpenTelemetry openTelemetry) {
        return GrpcTelemetry.create(openTelemetry);
    }

    /** Applied by Spring gRPC to every client channel (accounts-ledger, fraud-service). */
    @Bean
    @GlobalClientInterceptor
    public ClientInterceptor grpcTracingClientInterceptor(GrpcTelemetry grpcTelemetry) {
        return grpcTelemetry.createClientInterceptor();
    }
}
