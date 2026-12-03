package com.banking.accountsservice.grpc;

import io.grpc.Context;
import io.grpc.Contexts;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.instrumentation.grpc.v1_6.GrpcTelemetry;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.concurrent.TimeUnit;

@Component
@Lazy(false)
@ConditionalOnProperty(name = "ledger.grpc.enabled", havingValue = "true", matchIfMissing = true)
public class LedgerGrpcServer {
    private final Server server;

    // The Spring starter's OpenTelemetry bean, not GlobalOpenTelemetry: the starter does not register
    // a global instance, so GlobalOpenTelemetry.get() was a no-op and ledger server spans were never recorded.
    public LedgerGrpcServer(LedgerGrpcService service, OpenTelemetry openTelemetry,
                            @Value("${ledger.grpc.port:9092}") int port) throws IOException {
        GrpcTelemetry grpcTelemetry = GrpcTelemetry.create(openTelemetry);
        this.server = ServerBuilder.forPort(port)
                .intercept(grpcTelemetry.createServerInterceptor())
                .intercept(new HeaderInterceptor())
                .addService(service)
                .build()
                .start();
    }

    public int port() {
        return server.getPort();
    }

    @PreDestroy
    void stop() throws InterruptedException {
        server.shutdown().awaitTermination(3, TimeUnit.SECONDS);
    }

    private static final class HeaderInterceptor implements ServerInterceptor {
        @Override
        public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(ServerCall<ReqT, RespT> call, Metadata headers,
                                                                     ServerCallHandler<ReqT, RespT> next) {
            Context context = Context.current().withValue(LedgerGrpcService.HEADERS, headers);
            return Contexts.interceptCall(context, call, headers, next);
        }
    }
}
