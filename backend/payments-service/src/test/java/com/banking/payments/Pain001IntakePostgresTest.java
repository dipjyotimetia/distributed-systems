package com.banking.payments;

import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Date;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@EnabledIfEnvironmentVariable(named = "PAYMENTS_DB_URL", matches = ".+")
class Pain001IntakePostgresTest {
    private static final String SECRET = "synthetic-payments-smoke-test-key-123456789";

    private static String sample() throws IOException {
        try (var in = Pain001IntakePostgresTest.class.getResourceAsStream("/iso20022/pain.001.001.09-sample.xml")) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static HttpRequest xml(URI server, String token, String body) {
        var builder = HttpRequest.newBuilder(server.resolve("/api/v1/payments/iso20022/pain001"))
                .header("Content-Type", "application/xml");
        if (token != null) builder.header("Authorization", "Bearer " + token);
        return builder.POST(HttpRequest.BodyPublishers.ofString(body)).build();
    }

    private static String token(long id) {
        return Jwts.builder().claim("userId", id).expiration(Date.from(Instant.now().plusSeconds(60)))
                .signWith(Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8)), Jwts.SIG.HS256).compact();
    }

    @Test
    void acceptsAPain001MessageIdempotentlyAndAtomically() throws Exception {
        try (var context = (ServletWebServerApplicationContext) new SpringApplicationBuilder(PaymentsApplication.class)
                .web(WebApplicationType.SERVLET).properties("JWT_SECRET=" + SECRET, "server.port=0").run();
             var client = HttpClient.newHttpClient()) {
            var db = context.getBean(JdbcTemplate.class);
            URI server = URI.create("http://127.0.0.1:" + context.getWebServer().getPort());
            // Unique ids per run so the shared test database can be reused.
            String run = UUID.randomUUID().toString().substring(0, 8);
            String message = sample().replace("MSG-2026-11-20-0001", "M-" + run);
            long customer = 7_000_000L + Math.abs(run.hashCode() % 1_000_000);
            String token = token(customer);

            var unauthenticated = client.send(xml(server, null, message), HttpResponse.BodyHandlers.ofString());
            assertEquals(401, unauthenticated.statusCode());

            var accepted = client.send(xml(server, token, message), HttpResponse.BodyHandlers.ofString());
            assertEquals(202, accepted.statusCode(), accepted.body());
            assertTrue(accepted.body().contains("\"endToEndId\":\"INV-1001\""), accepted.body());
            assertTrue(accepted.body().contains("\"endToEndId\":\"INV-1002\""), accepted.body());
            assertEquals(2, db.queryForObject("SELECT count(*) FROM payments.payment WHERE customer_id = ?", Integer.class, customer));
            assertEquals(2550L, db.queryForObject("""
                    SELECT amount_minor FROM payments.payment WHERE customer_id = ? AND idempotency_key = ?
                    """, Long.class, customer, "iso:M-" + run + ":INV-1001"));
            assertEquals("033001654321", db.queryForObject("""
                    SELECT destination FROM payments.payment WHERE customer_id = ? AND idempotency_key = ?
                    """, String.class, customer, "iso:M-" + run + ":INV-1001"));

            // Re-sending the same message is safe: same payments, nothing new.
            var again = client.send(xml(server, token, message), HttpResponse.BodyHandlers.ofString());
            assertEquals(202, again.statusCode());
            assertEquals(2, db.queryForObject("SELECT count(*) FROM payments.payment WHERE customer_id = ?", Integer.class, customer));

            // The same MsgId:EndToEndId with different details is refused ...
            String changed = message.replace(">25.50</InstdAmt>", ">26.50</InstdAmt>")
                    .replace("<CtrlSum>125.50</CtrlSum>", "<CtrlSum>126.50</CtrlSum>");
            assertEquals(409, client.send(xml(server, token, changed), HttpResponse.BodyHandlers.ofString()).statusCode());

            // ... and a message that fails on its second transfer leaves its first, new transfer unrecorded.
            String partial = message.replace("INV-1001", "INV-NEW").replace(">100.00</InstdAmt>", ">101.00</InstdAmt>")
                    .replace("<CtrlSum>125.50</CtrlSum>", "<CtrlSum>126.50</CtrlSum>");
            assertEquals(409, client.send(xml(server, token, partial), HttpResponse.BodyHandlers.ofString()).statusCode());
            assertEquals(0, db.queryForObject("SELECT count(*) FROM payments.payment WHERE customer_id = ? AND idempotency_key = ?",
                    Integer.class, customer, "iso:M-" + run + ":INV-NEW"));
            assertEquals(2, db.queryForObject("SELECT count(*) FROM payments.payment WHERE customer_id = ?", Integer.class, customer));
        }
    }

    @Test
    void authenticatesBeforeReadingAndRefusesOversizeBodiesAndForgedNamespaceKeys() throws Exception {
        try (var context = (ServletWebServerApplicationContext) new SpringApplicationBuilder(PaymentsApplication.class)
                .web(WebApplicationType.SERVLET).properties("JWT_SECRET=" + SECRET, "server.port=0").run();
             var client = HttpClient.newHttpClient()) {
            URI server = URI.create("http://127.0.0.1:" + context.getWebServer().getPort());
            String huge = "<a>" + "x".repeat(2 * 1024 * 1024) + "</a>";
            assertEquals(401, client.send(xml(server, null, huge), HttpResponse.BodyHandlers.ofString()).statusCode());
            assertEquals(401, client.send(xml(server, "not-a-jwt", huge), HttpResponse.BodyHandlers.ofString()).statusCode());
            assertEquals(413, client.send(xml(server, token(9_100_000L), huge), HttpResponse.BodyHandlers.ofString()).statusCode());

            // A chunked body carries no Content-Length; it is still bounded while reading.
            var chunked = HttpRequest.newBuilder(server.resolve("/api/v1/payments/iso20022/pain001"))
                    .header("Content-Type", "application/xml").header("Authorization", "Bearer " + token(9_100_000L))
                    .POST(HttpRequest.BodyPublishers.ofInputStream(() -> new java.io.ByteArrayInputStream(huge.getBytes(StandardCharsets.UTF_8))))
                    .build();
            assertEquals(400, client.send(chunked, HttpResponse.BodyHandlers.ofString()).statusCode());

            // JSON clients cannot claim keys in the pain.001 namespace.
            var json = HttpRequest.newBuilder(server.resolve("/api/v1/payments"))
                    .header("Content-Type", "application/json").header("Authorization", "Bearer " + token(9_100_000L))
                    .header("Idempotency-Key", "iso:MSG-1:INV-1")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"accountId\":1,\"destination\":\"033001654321\",\"amountMinor\":100}")).build();
            assertEquals(400, client.send(json, HttpResponse.BodyHandlers.ofString()).statusCode());
        }
    }

    @Test
    void rejectsInvalidAndHostileMessagesWithoutEchoingContent() throws Exception {
        try (var context = (ServletWebServerApplicationContext) new SpringApplicationBuilder(PaymentsApplication.class)
                .web(WebApplicationType.SERVLET).properties("JWT_SECRET=" + SECRET, "server.port=0").run();
             var client = HttpClient.newHttpClient()) {
            var db = context.getBean(JdbcTemplate.class);
            URI server = URI.create("http://127.0.0.1:" + context.getWebServer().getPort());
            long customer = 8_000_000L + Math.abs(UUID.randomUUID().hashCode() % 1_000_000);
            String token = token(customer);

            String xxe = sample().replace("<?xml version=\"1.0\" encoding=\"UTF-8\"?>",
                    "<?xml version=\"1.0\"?><!DOCTYPE Document [<!ENTITY x SYSTEM \"file:///etc/passwd\">]>")
                    .replace("<Ustrd>Invoice 1001</Ustrd>", "<Ustrd>&x;</Ustrd>");
            var hostile = client.send(xml(server, token, xxe), HttpResponse.BodyHandlers.ofString());
            assertEquals(400, hostile.statusCode());
            assertTrue(hostile.body().contains("INVALID_PAIN001"));
            assertFalse(hostile.body().contains("root:"));

            var wrongType = client.send(xml(server, token, sample().replace("pain.001.001.09", "pain.001.001.03")),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(400, wrongType.statusCode());
            var notXml = client.send(xml(server, token, "{\"json\":true}"), HttpResponse.BodyHandlers.ofString());
            assertEquals(400, notXml.statusCode());

            // A rejected message leaves nothing behind.
            assertEquals(0, db.queryForObject("SELECT count(*) FROM payments.payment WHERE customer_id = ?", Integer.class, customer));
        }
    }

    @Test
    void futureDatedPaymentsStayScheduledUntilTheExecutionDate() throws Exception {
        try (var context = (ServletWebServerApplicationContext) new SpringApplicationBuilder(PaymentsApplication.class)
                .web(WebApplicationType.SERVLET).properties("JWT_SECRET=" + SECRET, "server.port=0").run();
             var client = HttpClient.newHttpClient()) {
            var db = context.getBean(JdbcTemplate.class);
            var release = context.getBean(PaymentRelease.class);
            URI server = URI.create("http://127.0.0.1:" + context.getWebServer().getPort());
            String run = UUID.randomUUID().toString().substring(0, 8);
            String message = sample()
                    .replace("MSG-2026-11-20-0001", "F-" + run)
                    .replace("<Dt>2026-11-20</Dt>", "<Dt>2099-06-01</Dt>");
            long customer = 6_000_000L + Math.abs(run.hashCode() % 1_000_000);
            var accepted = client.send(xml(server, token(customer), message), HttpResponse.BodyHandlers.ofString());
            assertEquals(202, accepted.statusCode(), accepted.body());
            assertTrue(accepted.body().contains("\"status\":\"SCHEDULED\""), accepted.body());
            assertEquals(0, workflowRows(db, customer));
            assertEquals(LocalDate.parse("2099-06-01"), db.queryForObject("""
                    SELECT requested_execution_date FROM payments.payment WHERE customer_id = ? LIMIT 1
                    """, LocalDate.class, customer));

            assertEquals(0, release.releaseDue(LocalDate.parse("2099-05-31")));
            assertEquals(0, workflowRows(db, customer));
            assertEquals("SCHEDULED", db.queryForObject(
                    "SELECT status FROM payments.payment WHERE customer_id = ? LIMIT 1", String.class, customer));

            assertEquals(2, release.releaseDue(LocalDate.parse("2099-06-01")));
            assertEquals(2, workflowRows(db, customer));
            assertEquals(0, db.queryForObject(
                    "SELECT count(*) FROM payments.payment WHERE customer_id = ? AND status <> 'PENDING'", Integer.class, customer));
            assertEquals(0, release.releaseDue(LocalDate.parse("2099-06-02")));
            assertEquals(2, workflowRows(db, customer));
        }
    }

    @Test
    void resendingAMessageAcceptedBeforeExecutionDatesWereStoredIsStillIdempotent() throws Exception {
        try (var context = (ServletWebServerApplicationContext) new SpringApplicationBuilder(PaymentsApplication.class)
                .web(WebApplicationType.SERVLET).properties("JWT_SECRET=" + SECRET, "server.port=0").run();
             var client = HttpClient.newHttpClient()) {
            var db = context.getBean(JdbcTemplate.class);
            URI server = URI.create("http://127.0.0.1:" + context.getWebServer().getPort());
            String run = UUID.randomUUID().toString().substring(0, 8);
            String message = sample().replace("MSG-2026-11-20-0001", "L-" + run);
            long customer = 5_000_000L + Math.abs(run.hashCode() % 1_000_000);
            String token = token(customer);

            assertEquals(202, client.send(xml(server, token, message), HttpResponse.BodyHandlers.ofString()).statusCode());
            // Rows written before V10 have no requested_execution_date.
            db.update("UPDATE payments.payment SET requested_execution_date = NULL WHERE customer_id = ?", customer);

            var again = client.send(xml(server, token, message), HttpResponse.BodyHandlers.ofString());
            assertEquals(202, again.statusCode(), again.body());
            assertEquals(2, db.queryForObject("SELECT count(*) FROM payments.payment WHERE customer_id = ?", Integer.class, customer));

            // A different amount under the same key still conflicts.
            String changed = message.replace(">25.50</InstdAmt>", ">26.50</InstdAmt>")
                    .replace("<CtrlSum>125.50</CtrlSum>", "<CtrlSum>126.50</CtrlSum>");
            assertEquals(409, client.send(xml(server, token, changed), HttpResponse.BodyHandlers.ofString()).statusCode());
        }
    }

    private static int workflowRows(JdbcTemplate db, long customer) {
        return db.queryForObject("""
                SELECT count(*) FROM payments.outbox o
                JOIN payments.payment p ON p.id = o.payment_id
                WHERE p.customer_id = ? AND o.destination = 'WORKFLOW'
                """, Integer.class, customer);
    }
}
