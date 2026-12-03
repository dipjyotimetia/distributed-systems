package com.banking.apigateway.config;

import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.util.List;
import java.util.function.Predicate;

@Component
public class RouterValidator {

    public static final List<String> publicEndpoints = List.of(
            "/api/v1/users/register",
            "/api/v1/users/login",
            // Authenticated by the refresh token in the body, not by an access token.
            "/api/v1/users/refresh",
            "/api/v1/users/logout",
            "/api/v1/users/check-username",
            "/api/v1/users/check-email"
    );

    // A path is public only when it is exactly one of the public endpoints after
    // normalisation. Substring matching let crafted paths such as
    // /api/v1/accounts/1/api/v1/users/login skip the token check.
    public Predicate<ServerHttpRequest> requiresAuthentication =
            request -> !publicEndpoints.contains(normalize(request.getURI()));

    static String normalize(URI uri) {
        String path = uri.getPath();
        if (path == null || path.isEmpty()) {
            return "/";
        }
        path = path.replaceAll("/{2,}", "/");
        path = URI.create("http://gateway").resolve(encodeForResolve(path)).normalize().getPath();
        if (path.length() > 1 && path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }
        return path;
    }

    // URI#resolve needs a syntactically valid path; percent-encode characters that are
    // not allowed raw so normalisation cannot throw on unusual input.
    private static String encodeForResolve(String path) {
        StringBuilder out = new StringBuilder(path.length());
        for (char c : path.toCharArray()) {
            if (c == '/' || c == '.' || c == '-' || c == '_' || c == '~' || Character.isLetterOrDigit(c) && c < 128) {
                out.append(c);
            } else {
                for (byte b : String.valueOf(c).getBytes(java.nio.charset.StandardCharsets.UTF_8)) {
                    out.append('%').append(String.format("%02X", b & 0xff));
                }
            }
        }
        return out.toString();
    }
}
