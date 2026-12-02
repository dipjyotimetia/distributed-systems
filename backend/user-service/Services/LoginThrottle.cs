using Microsoft.EntityFrameworkCore;
using UserServiceDotnet.Data;
using UserServiceDotnet.Models;

namespace UserServiceDotnet.Services;

/// <summary>Raised when too many logins failed for one username or email in the window.</summary>
public sealed class TooManyLoginAttemptsException : Exception
{
    public TimeSpan RetryAfter { get; }

    public TooManyLoginAttemptsException(TimeSpan retryAfter) : base("Too many failed login attempts")
    {
        RetryAfter = retryAfter;
    }
}

/// <summary>
/// Per-account failed-login throttle that does not depend on the client IP, which a caller can
/// vary. After LoginFailureLimit failures for a username or email within LoginFailureWindow,
/// further attempts for it are refused until the oldest failure ages out of the window. The
/// counter is keyed by what was submitted, existing account or not, so the answer does not reveal
/// which accounts exist. State is in Postgres, so it holds across replicas and restarts. The
/// trade-off is that anyone can lock a known username out for a while; the gateway's per-IP
/// limits bound how fast one source can do that.
/// </summary>
public class LoginThrottle
{
    private readonly AppDbContext _db;
    private readonly AuthOptions _options;

    public LoginThrottle(AppDbContext db, AuthOptions options)
    {
        _db = db;
        _options = options;
    }

    public static string KeyFor(string usernameOrEmail)
    {
        var key = usernameOrEmail.Trim().ToLowerInvariant();
        return key.Length <= 100 ? key : key[..100];
    }

    /// <summary>Throws <see cref="TooManyLoginAttemptsException"/> when the limit is already reached.</summary>
    public async Task EnsureAllowedAsync(string usernameOrEmail)
    {
        var key = KeyFor(usernameOrEmail);
        var now = DateTime.UtcNow;
        var since = now - _options.LoginFailureWindow;

        var recent = _db.LoginFailures.AsNoTracking().Where(f => f.LoginKey == key && f.AttemptedAt > since);
        if (await recent.CountAsync() < _options.LoginFailureLimit)
            return;

        var oldest = await recent.MinAsync(f => f.AttemptedAt);
        var retryAfter = oldest + _options.LoginFailureWindow - now;
        throw new TooManyLoginAttemptsException(retryAfter > TimeSpan.Zero ? retryAfter : TimeSpan.FromSeconds(1));
    }

    public async Task RecordFailureAsync(string usernameOrEmail)
    {
        _db.LoginFailures.Add(new LoginFailure { LoginKey = KeyFor(usernameOrEmail), AttemptedAt = DateTime.UtcNow });
        await _db.SaveChangesAsync();
    }

    public async Task ClearAsync(string usernameOrEmail)
    {
        var key = KeyFor(usernameOrEmail);
        await _db.Database.ExecuteSqlInterpolatedAsync($@"
            DELETE FROM user_service.login_failures WHERE login_key = {key}");
    }
}
