using Microsoft.EntityFrameworkCore;
using Microsoft.Extensions.Configuration;
using Microsoft.Extensions.Logging.Abstractions;
using UserServiceDotnet.Data;
using UserServiceDotnet.Services;
using Xunit;

namespace UserServiceDotnet.Tests;

/// <summary>Runs only when USER_SERVICE_TEST_DATABASE_URL points at a scratch Postgres database.</summary>
public sealed class DatabaseFactAttribute : FactAttribute
{
    public const string Variable = "USER_SERVICE_TEST_DATABASE_URL";

    public DatabaseFactAttribute()
    {
        if (string.IsNullOrEmpty(Environment.GetEnvironmentVariable(Variable)))
            Skip = $"{Variable} is not set";
    }
}

/// <summary>
/// Refresh rotation, reuse detection, revocation and the login throttle against a real
/// database, using the same DDL the service applies at startup (UserSchema.Ddl).
/// </summary>
public class DatabaseTests : IAsyncLifetime
{
    private const string Secret = "database-tests-secret-that-is-longer-than-32-bytes";

    private AppDbContext _db = null!;
    private long _userId;

    public async Task InitializeAsync()
    {
        var connection = Environment.GetEnvironmentVariable(DatabaseFactAttribute.Variable);
        if (string.IsNullOrEmpty(connection))
            return;

        _db = new AppDbContext(new DbContextOptionsBuilder<AppDbContext>().UseNpgsql(connection).Options);
        await _db.Database.ExecuteSqlRawAsync("CREATE SCHEMA IF NOT EXISTS user_service");
        await _db.Database.ExecuteSqlRawAsync(UserSchema.Ddl);
        var unique = Guid.NewGuid().ToString("N")[..12];
        // INSERT ... RETURNING is not composable SQL: EF cannot wrap it in a subquery for
        // SingleAsync, so materialise the rows first and take the single value client-side.
        _userId = (await _db.Database.SqlQuery<long>($@"
            INSERT INTO user_service.users (username, email, password_hash)
            VALUES ({"u" + unique}, {unique + "@example.com"}, 'x')
            RETURNING id AS ""Value""").ToListAsync()).Single();
    }

    public async Task DisposeAsync()
    {
        if (_db == null)
            return;
        await _db.Database.ExecuteSqlInterpolatedAsync($"DELETE FROM user_service.users WHERE id = {_userId}");
        await _db.DisposeAsync();
    }

    private RefreshTokenService Tokens(AuthOptions? options = null) =>
        new(_db, options ?? new AuthOptions { Secret = Secret }, NullLogger<RefreshTokenService>.Instance);

    [DatabaseFact]
    public async Task RotationReturnsASuccessorAndTheOldTokenIsSpent()
    {
        var service = Tokens();
        var first = await service.IssueAsync(_userId);

        var rotated = await service.RotateAsync(first.Token);

        Assert.Equal(RotationStatus.Rotated, rotated.Status);
        Assert.NotEqual(first.Token, rotated.Token!.Token);
        Assert.Equal(_userId, rotated.User!.Id);
    }

    [DatabaseFact]
    public async Task ATokenPresentedAgainWithinTheGraceGetsASiblingInTheSameFamily()
    {
        var service = Tokens();
        var first = await service.IssueAsync(_userId);
        var winner = await service.RotateAsync(first.Token);
        var duplicate = await service.RotateAsync(first.Token);

        Assert.Equal(RotationStatus.Rotated, duplicate.Status);
        Assert.NotEqual(winner.Token!.Token, duplicate.Token!.Token);

        // Both successors work, and the first successor's lineage is recorded.
        Assert.Equal(RotationStatus.Rotated, (await service.RotateAsync(winner.Token.Token)).Status);
        Assert.Equal(RotationStatus.Rotated, (await service.RotateAsync(duplicate.Token.Token)).Status);
        var replacedBy = await _db.Database.SqlQuery<long?>($@"
            SELECT replaced_by_id AS ""Value"" FROM user_service.refresh_tokens
            WHERE token_hash = {RefreshTokenCodec.Hash(first.Token)}").SingleAsync();
        Assert.NotNull(replacedBy);
    }

    [DatabaseFact]
    public async Task ReuseAfterTheGraceRevokesTheWholeFamily()
    {
        var service = Tokens(new AuthOptions { Secret = Secret, ReuseGrace = TimeSpan.FromMilliseconds(1) });
        var first = await service.IssueAsync(_userId);
        var successor = await service.RotateAsync(first.Token);
        await Task.Delay(50);

        Assert.Equal(RotationStatus.ReuseDetected, (await service.RotateAsync(first.Token)).Status);
        // The successor is revoked too: a thief and the owner both lose the session.
        Assert.Equal(RotationStatus.Invalid, (await service.RotateAsync(successor.Token!.Token)).Status);
    }

    [DatabaseFact]
    public async Task LogoutRevokesTheFamilyAndUnknownTokensAreIgnored()
    {
        var service = Tokens();
        var first = await service.IssueAsync(_userId);
        var successor = await service.RotateAsync(first.Token);

        await service.RevokeAsync(successor.Token!.Token);
        await service.RevokeAsync("not-a-token");

        Assert.Equal(RotationStatus.Invalid, (await service.RotateAsync(successor.Token.Token)).Status);
    }

    [DatabaseFact]
    public async Task ARefreshTokenNeverOutlivesTheSessionCap()
    {
        var options = new AuthOptions { Secret = Secret, RefreshTokenTtl = TimeSpan.FromDays(7), MaxSessionAge = TimeSpan.FromDays(10) };
        var service = Tokens(options);
        var first = await service.IssueAsync(_userId);
        // Pretend the login happened 8 days ago: 2 days of the 10-day cap remain.
        await _db.Database.ExecuteSqlInterpolatedAsync($@"
            UPDATE user_service.refresh_tokens SET family_created_at = {DateTime.UtcNow.AddDays(-8)}
            WHERE user_id = {_userId}");

        var rotated = await service.RotateAsync(first.Token);

        Assert.True(rotated.Token!.ExpiresAt < DateTime.UtcNow.AddDays(2).AddMinutes(1));
    }

    [DatabaseFact]
    public async Task LoginThrottleBlocksAfterTheLimitAndClearsOnSuccess()
    {
        var options = new AuthOptions { Secret = Secret, LoginFailureLimit = 3 };
        var throttle = new LoginThrottle(_db, options);
        var name = "Throttle-" + Guid.NewGuid().ToString("N");

        for (var i = 0; i < 3; i++)
        {
            await throttle.EnsureAllowedAsync(name);
            await throttle.RecordFailureAsync(name);
        }

        var blocked = await Assert.ThrowsAsync<TooManyLoginAttemptsException>(() => throttle.EnsureAllowedAsync(name.ToUpperInvariant()));
        Assert.True(blocked.RetryAfter > TimeSpan.Zero);

        await throttle.ClearAsync(name);
        await throttle.EnsureAllowedAsync(name);
    }

    [DatabaseFact]
    public async Task ASuccessfulLoginRecordsWhenTheUserSignedIn()
    {
        var options = new AuthOptions { Secret = Secret };
        var hash = BCrypt.Net.BCrypt.HashPassword("correct-horse");
        await _db.Database.ExecuteSqlInterpolatedAsync(
            $"UPDATE user_service.users SET password_hash = {hash} WHERE id = {_userId}");
        var username = await _db.Users.Where(user => user.Id == _userId).Select(user => user.Username).SingleAsync();
        var service = new UserService(
            _db,
            new IdentityVerificationService(new HttpClient(), NullLogger<IdentityVerificationService>.Instance, new ConfigurationBuilder().Build()),
            NullLogger<UserService>.Instance,
            new JwtTokenService(options),
            Tokens(options),
            new LoginThrottle(_db, options));

        await Assert.ThrowsAsync<InvalidOperationException>(() => service.Authenticate(username, "wrong-password"));
        Assert.Null(await _db.Users.Where(user => user.Id == _userId).Select(user => user.LastLoginAt).SingleAsync());

        var before = DateTime.UtcNow.AddSeconds(-1);
        await service.Authenticate(username, "correct-horse");
        var signedInAt = await _db.Users.Where(user => user.Id == _userId).Select(user => user.LastLoginAt).SingleAsync();
        Assert.NotNull(signedInAt);
        Assert.InRange(signedInAt!.Value, before, DateTime.UtcNow.AddSeconds(5));
    }
}
