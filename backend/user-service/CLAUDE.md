# user-service (.NET 10)

- Build: `dotnet build backend/user-service`. Tests are in the sibling project: `dotnet test backend/user-service-tests` (single: `--filter FullyQualifiedName~TokenTests`).
- `DatabaseTests` run only with `USER_SERVICE_TEST_DATABASE_URL` set (see the `test-user-service` job in `.github/workflows/ci.yml`).
- Issues JWTs. It is the only backend without JWT validation middleware. Token, refresh-rotation, and option rules are unit-tested in `user-service-tests`.
- `Generated/` looks like openapi-generator output, but **no generator exists in the repo**. Keep it in line with `contracts/openapi/users.yaml` by hand (see `docs/authentication.md`). CI does not diff it.
- Replay: `make replay-validation` (expects `publish/user-service-dotnet.dll`).
