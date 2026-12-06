package com.banking.accountsservice.grpc;

import io.grpc.Context;
import io.grpc.Contexts;
import io.grpc.Grpc;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import io.grpc.netty.GrpcSslContexts;
import io.netty.handler.ssl.ClientAuth;
import io.netty.handler.ssl.SslContext;

import javax.naming.InvalidNameException;
import javax.naming.ldap.LdapName;
import javax.naming.ldap.Rdn;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSession;
import java.io.File;
import java.io.IOException;
import java.security.cert.CertificateParsingException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Mutual TLS for the ledger gRPC server (docs/security-architecture.md). The server presents
 * {@code MTLS_CERT}/{@code MTLS_KEY}, requires a client certificate signed by {@code MTLS_CA}, speaks
 * TLS 1.3 only, and admits only callers whose certificate CN or DNS SAN is in
 * {@code MTLS_ALLOWED_CLIENTS}. The allowlist is checked on every call, so it also covers resumed
 * sessions. Movements stay HMAC-signed; this adds authenticated, encrypted transport underneath.
 *
 * <p>The allowlist interceptor also publishes the caller's certificate identities in
 * {@link #CLIENT_IDENTITIES}, so {@link LedgerGrpcService} can restrict what a caller may move
 * ({@code MTLS_DEBIT_ONLY_CLIENTS}, see {@link #debitOnly}). The movement HMAC key is shared by every
 * ledger caller, so the HMAC alone cannot tell cards-service from transactions-service.
 */
final class LedgerMtls {
    /** Certificate CN and DNS SANs of the authenticated caller; unset when mTLS is disabled. */
    static final Context.Key<List<String>> CLIENT_IDENTITIES = Context.key("ledger-client-identities");

    private LedgerMtls() {
    }

    static SslContext serverContext(String cert, String key, String ca) throws IOException {
        for (String[] named : new String[][] {{"MTLS_CERT", cert}, {"MTLS_KEY", key}, {"MTLS_CA", ca}}) {
            if (named[1] == null || named[1].isBlank()) {
                throw new IllegalStateException("ledger.grpc.tls.enabled=true requires " + named[0]);
            }
        }
        return GrpcSslContexts.forServer(new File(cert), new File(key))
                .trustManager(new File(ca))
                .clientAuth(ClientAuth.REQUIRE)
                .protocols("TLSv1.3")
                .build();
    }

    /** Parses the comma-separated allowlist; an empty list is refused because the ledger fails closed. */
    static Set<String> allowedClients(String csv) {
        Set<String> allowed = new LinkedHashSet<>();
        if (csv != null) {
            Arrays.stream(csv.split(",")).map(String::trim).filter(s -> !s.isEmpty()).forEach(allowed::add);
        }
        if (allowed.isEmpty()) {
            throw new IllegalStateException("ledger.grpc.tls.enabled=true requires MTLS_ALLOWED_CLIENTS (client identities)");
        }
        return allowed;
    }

    static ServerInterceptor allowlist(Set<String> allowed) {
        return new ServerInterceptor() {
            @Override
            public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(ServerCall<ReqT, RespT> call, Metadata headers,
                                                                         ServerCallHandler<ReqT, RespT> next) {
                SSLSession session = call.getAttributes().get(Grpc.TRANSPORT_ATTR_SSL_SESSION);
                List<String> names = session == null ? List.of() : identities(session);
                if (names.stream().noneMatch(allowed::contains)) {
                    call.close(Status.PERMISSION_DENIED.withDescription("Client certificate identity is not allowed"), new Metadata());
                    return new ServerCall.Listener<>() {
                    };
                }
                Context context = Context.current().withValue(CLIENT_IDENTITIES, List.copyOf(names));
                return Contexts.interceptCall(context, call, headers, next);
            }
        };
    }

    /** Parses {@code MTLS_DEBIT_ONLY_CLIENTS}; an empty value restricts nobody. */
    static Set<String> clientSet(String csv) {
        Set<String> clients = new LinkedHashSet<>();
        if (csv != null) {
            Arrays.stream(csv.split(",")).map(String::trim).filter(s -> !s.isEmpty()).forEach(clients::add);
        }
        return Set.copyOf(clients);
    }

    /**
     * Whether the caller is limited to debit-only movements (a source account and no destination). A caller
     * is limited when any of its certificate identities is listed, so a certificate cannot escape the limit by
     * also carrying an unrestricted name. Null identities mean mTLS is off: no caller identity, no limit.
     */
    static boolean debitOnly(List<String> identities, Set<String> debitOnlyClients) {
        return identities != null && identities.stream().anyMatch(debitOnlyClients::contains);
    }

    /** The peer leaf certificate's CN followed by its DNS SANs; empty when there is no certificate. */
    static List<String> identities(SSLSession session) {
        try {
            if (!(session.getPeerCertificates()[0] instanceof X509Certificate leaf)) {
                return List.of();
            }
            List<String> names = new ArrayList<>();
            for (Rdn rdn : new LdapName(leaf.getSubjectX500Principal().getName()).getRdns()) {
                if ("CN".equalsIgnoreCase(rdn.getType())) {
                    names.add(String.valueOf(rdn.getValue()));
                }
            }
            if (leaf.getSubjectAlternativeNames() != null) {
                for (List<?> san : leaf.getSubjectAlternativeNames()) {
                    if (Integer.valueOf(2).equals(san.get(0))) { // dNSName
                        names.add(String.valueOf(san.get(1)));
                    }
                }
            }
            return names;
        } catch (SSLPeerUnverifiedException | InvalidNameException | CertificateParsingException | RuntimeException e) {
            return List.of();
        }
    }
}
