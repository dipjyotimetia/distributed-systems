package com.banking.payments;

import com.sun.net.httpserver.HttpServer;
import fraud.v1.Fraud.FraudCheckResponse;
import fraud.v1.Fraud.TransactionRequest;
import fraud.v1.FraudCheckerGrpc;
import io.grpc.Grpc;
import io.grpc.InsecureServerCredentials;
import io.grpc.Server;
import io.grpc.stub.StreamObserver;
import io.opentelemetry.api.OpenTelemetry;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * A fraud service that approves everything and a compliance search that matches only the listed terms, like
 * the provider fixture used by the integration tests. {@link #checks()} is a real {@link PaymentChecks} on them.
 */
final class ScreeningStubs implements AutoCloseable {
    static final Set<String> LISTED = Set.of("SCREEN000001", "Listed Person");
    private static final String MATCH = "{\"content\":{\"data\":{\"total_matches\":1,\"risk_level\":\"high\"}}}";
    private static final String CLEAR = "{\"content\":{\"data\":{\"total_matches\":0,\"risk_level\":\"low\"}}}";

    private final List<String> searched = new CopyOnWriteArrayList<>();
    private final Server fraud;
    private final HttpServer compliance;
    private final PaymentChecks checks;

    ScreeningStubs() throws IOException {
        fraud = Grpc.newServerBuilderForPort(0, InsecureServerCredentials.create())
                .addService(new FraudCheckerGrpc.FraudCheckerImplBase() {
                    @Override
                    public void checkTransaction(TransactionRequest request, StreamObserver<FraudCheckResponse> response) {
                        response.onNext(FraudCheckResponse.newBuilder().setApproved(true).build());
                        response.onCompleted();
                    }
                }).build().start();
        compliance = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        var json = new ObjectMapper();
        compliance.createContext("/searches", exchange -> {
            String term = json.readTree(exchange.getRequestBody().readAllBytes()).path("search_term").stringValue();
            searched.add(term);
            byte[] reply = (LISTED.contains(term) ? MATCH : CLEAR).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, reply.length);
            try (var out = exchange.getResponseBody()) {
                out.write(reply);
            }
        });
        compliance.start();
        checks = new PaymentChecks("localhost:" + fraud.getPort(),
                URI.create("http://127.0.0.1:" + compliance.getAddress().getPort() + "/searches"), "synthetic",
                "localhost:1", "synthetic-movement-secret", json, OpenTelemetry.noop(), "4829");
    }

    PaymentChecks checks() {
        return checks;
    }

    /** Every compliance search term received, in order. */
    List<String> searched() {
        return List.copyOf(searched);
    }

    @Override
    public void close() {
        checks.close();
        fraud.shutdownNow();
        compliance.stop(0);
    }
}
