# user-service (.NET 10)

- Build: `dotnet build backend/user-service`. Tests are in the sibling project: `dotnet test backend/user-service-tests` (single: `--filter FullyQualifiedName~TokenTests`).
- `DatabaseTests` run only with `USER_SERVICE_TEST_DATABASE_URL` set (see the `test-user-service` job in `.github/workflows/ci.yml`).
- Issues JWTs. It is the only backend without JWT validation middleware. Token, refresh-rotation, and option rules are unit-tested in `user-service-tests`. `PATCH /api/v1/users/profile` updates contact details only: absent fields stay, null or blank clears, and a stored address requires an ISO country. A successful password login stores `users.last_login_at` and the profile returns it as `lastLoginAt`. A failed login does not. Refresh does not move it.
- `Generated/` looks like openapi-generator output, but **no generator exists in the repo**. Keep it in line with `contracts/openapi/users.yaml` by hand (see `docs/authentication.md`). CI does not diff it.
- Replay: `make replay-validation` (expects `publish/user-service-dotnet.dll`).
- Required env, no fallbacks: `JWT_SECRET`, `DB_PASSWORD`, and `SIM_USER_PASSWORD` when `SEED_SIM_USERS=true` (sim-user seeding is off otherwise). Tokens carry `iss`/`aud` from `JWT_ISSUER`/`JWT_AUDIENCE`, which must match the gateway's.
- Identity providers (Socure/Jumio/HIBP) are off unless `*_BASE_URL` is set. Never log a raw email; use `IdentityVerificationService.MaskEmail`.
