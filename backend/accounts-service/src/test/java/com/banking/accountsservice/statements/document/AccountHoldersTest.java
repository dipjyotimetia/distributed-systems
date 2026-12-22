package com.banking.accountsservice.statements.document;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class AccountHoldersTest {
    @Test
    void readsTheCustomersOwnProfileAndDoesWithoutItWhenRefused() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/users/profile", exchange -> {
            boolean known = "Bearer mine".equals(exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] body = """
                    {"success":true,"data":{"username":"zoe","legalName":"Zoe Chan","addressLine1":null,
                     "locality":"Sydney","region":"NSW","postalCode":"2000"}}
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(known ? 200 : 401, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            var holders = new AccountHolders("http://127.0.0.1:" + server.getAddress().getPort());
            assertEquals(List.of("Zoe Chan", "Sydney NSW 2000"), holders.addressBlock("Bearer mine"));
            assertEquals(List.of(), holders.addressBlock("Bearer other"));
            assertEquals(List.of(), holders.addressBlock(null));
        } finally {
            server.stop(0);
        }
    }
}
