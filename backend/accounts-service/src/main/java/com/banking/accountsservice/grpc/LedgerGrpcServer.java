package com.banking.accountsservice.grpc;

import io.grpc.Context;
import io.grpc.Contexts;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.netty.NettyServerBuilder;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.instrumentation.grpc.v1_6.GrpcTelemetry;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
    private static final Logger LOG = LoggerFactory.getLogger(LedgerGrpcServer.class);
    private final Server server;

    // The Spring starter's OpenTelemetry bean, not GlobalOpenTelemetry: the starter does not register
    // a global instance, so GlobalOpenTelemetry.get() was a no-op and ledger server spans were never recorded.
    public LedgerGrpcServer(LedgerGrpcService service, OpenTelemetry openTelemetry,
                            @Value("${ledger.grpc.port:9092}") int port,
                            @Value("${ledger.grpc.tls.enabled:false}") boolean tls,
                            @Value("${ledger.grpc.tls.cert:}") String cert,
                            @Value("${ledger.grpc.tls.key:}") String key,
                            @Value("${ledger.grpc.tls.ca:}") String ca,
                            @Value("${ledger.grpc.tls.allowed-clients:}") String allowedClients) throws IOException {
        GrpcTelemetry grpcTelemetry = GrpcTelemetry.create(openTelemetry);
        NettyServerBuilder builder = NettyServerBuilder.forPort(port);
        if (tls) {
            builder.sslContext(LedgerMtls.serverContext(cert, key, ca));
        } else {
            LOG.warn("ledger gRPC mutual TLS disabled (profile mtls not active): the ledger hop is plaintext + HMAC only");
        }
        // Interceptors added last run first, so the identity check precedes tracing and signature handling.
        builder.intercept(grpcTelemetry.createServerInterceptor()).intercept(new HeaderInterceptor());
        if (tls) {
            builder.intercept(LedgerMtls.allowlist(LedgerMtls.allowedClients(allowedClients)));
        }
        this.server = builder.addService(service).build().start();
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
