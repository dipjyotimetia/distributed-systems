# api-gateway (Spring Cloud Gateway / WebFlux, Gradle `:api-gateway`)

- Routes are defined **in code** in `config/GatewayConfig.java`, not YAML. Public (no-JWT) paths are in `config/RouterValidator.java`.
- Filters live in `filter/`: auth, rate-limit problem, request size, fault injection, and trace propagation.
- Test: `./gradlew :api-gateway:test --tests '*ClassName'` (no env-gated tests). Replay: `make -C backend/api-gateway replay-gate`. Bump `serviceVersion` for code changes.
- Each business route has its own circuit breaker and timeout under `gateway.resilience.*` (`application.yml`). Keep edge timeouts under 30s, because the frontend gives up at 30s.
- Retries apply to GET/HEAD only.
- The payments and openbanking routes register only when their `*_SERVICE_URL` is non-blank. Payments exists on the payments overlay only.
- Rate-limit key is `X-User-Id`. `IdentityHeaderStripFilter` (global) and AuthenticationFilter strip client-sent identity headers on every route; only AuthenticationFilter sets `X-User-Id`, and a token without `userId` is a 401. Never trust a client-supplied `X-User-Id` downstream.
- `JWT_SECRET` has no default. Tokens must carry `iss`/`aud` matching `JWT_ISSUER`/`JWT_AUDIENCE` (same values as user-service).
- Rate limiting fails open on Redis timeouts (250ms).
- `CorsHardeningValidator` refuses a wildcard origin combined with credentials at startup.
- `FAULT_INJECTION_RATE` defaults to 0, which means off.
- Keep OpenTelemetry instrumentation.
