using System.Text;

namespace UserServiceDotnet.Services;

/// <summary>
/// Token settings read from configuration (environment variables in Compose and Kubernetes):
/// JWT_SECRET, JWT_SECRET_PREVIOUS (optional, verify-only), JWT_KID / JWT_KID_PREVIOUS (optional
/// overrides of the derived key ids), ACCESS_TOKEN_TTL_MINUTES (15), REFRESH_TOKEN_TTL_DAYS (7),
/// REFRESH_MAX_SESSION_DAYS (30, absolute cap on a refresh-token family), REFRESH_REUSE_GRACE_SECONDS
/// (30), LOGIN_FAILURE_LIMIT (10) and LOGIN_FAILURE_WINDOW_MINUTES (15).
/// </summary>
public sealed class AuthOptions
{
    public const string DefaultSecret = "local-jwt-secret-key-for-banking-app";
    public const int MinSecretBytes = 32;

    // Demo secrets shipped in docker-compose.yml and the service defaults.
    private static readonly string[] KnownDefaultSecrets =
    {
        DefaultSecret,
        "banking-app-super-secret-key-change-this-in-production-256-bit",
    };

    public string Secret { get; init; } = DefaultSecret;

    /// <summary>The key that signed tokens before the last rotation. Never used to sign.</summary>
    public string? PreviousSecret { get; init; }

    /// <summary>Explicit key id for <see cref="Secret"/>; derived from the secret when null.</summary>
    public string? Kid { get; init; }

    public string? PreviousKid { get; init; }

    public bool RequireNonDefaultSecret { get; init; }

    public TimeSpan AccessTokenTtl { get; init; } = TimeSpan.FromMinutes(15);

    public TimeSpan RefreshTokenTtl { get; init; } = TimeSpan.FromDays(7);

    /// <summary>A refresh-token family stops renewing this long after its login, however active.</summary>
    public TimeSpan MaxSessionAge { get; init; } = TimeSpan.FromDays(30);

    /// <summary>
    /// A refresh token that was exchanged this recently and is presented again is treated as a
    /// duplicate request (two tabs, a retry), not as theft.
    /// </summary>
    public TimeSpan ReuseGrace { get; init; } = TimeSpan.FromSeconds(30);

    public int LoginFailureLimit { get; init; } = 10;

    public TimeSpan LoginFailureWindow { get; init; } = TimeSpan.FromMinutes(15);

    public static AuthOptions From(IConfiguration configuration)
    {
        return new AuthOptions
        {
            Secret = configuration["JWT_SECRET"] ?? DefaultSecret,
            PreviousSecret = NullIfBlank(configuration["JWT_SECRET_PREVIOUS"]),
            Kid = NullIfBlank(configuration["JWT_KID"]),
            PreviousKid = NullIfBlank(configuration["JWT_KID_PREVIOUS"]),
            RequireNonDefaultSecret = string.Equals(configuration["JWT_REQUIRE_NON_DEFAULT_SECRET"], "true",
                StringComparison.OrdinalIgnoreCase),
            AccessTokenTtl = TimeSpan.FromMinutes(PositiveNumber(configuration["ACCESS_TOKEN_TTL_MINUTES"], 15)),
            RefreshTokenTtl = TimeSpan.FromDays(PositiveNumber(configuration["REFRESH_TOKEN_TTL_DAYS"], 7)),
            MaxSessionAge = TimeSpan.FromDays(PositiveNumber(configuration["REFRESH_MAX_SESSION_DAYS"], 30)),
            ReuseGrace = TimeSpan.FromSeconds(PositiveNumber(configuration["REFRESH_REUSE_GRACE_SECONDS"], 30)),
            LoginFailureLimit = (int)PositiveNumber(configuration["LOGIN_FAILURE_LIMIT"], 10),
            LoginFailureWindow = TimeSpan.FromMinutes(PositiveNumber(configuration["LOGIN_FAILURE_WINDOW_MINUTES"], 15)),
        };
    }

    /// <summary>
    /// Throws when a secret is too short to be an HS256 key. Returns warnings (not errors) for the
    /// demo secrets, which Compose still uses; set JWT_REQUIRE_NON_DEFAULT_SECRET=true in any real
    /// deployment to make them fatal.
    /// </summary>
    public IReadOnlyList<string> Validate()
    {
        var warnings = new List<string>();
        foreach (var (name, secret) in new[] { ("JWT_SECRET", Secret), ("JWT_SECRET_PREVIOUS", PreviousSecret) })
        {
            if (secret == null)
                continue;
            if (Encoding.UTF8.GetByteCount(secret) < MinSecretBytes)
                throw new InvalidOperationException($"{name} must be at least {MinSecretBytes} bytes long");
            if (Array.IndexOf(KnownDefaultSecrets, secret) >= 0)
            {
                var message = $"{name} is a well-known demo secret; set a private value";
                if (RequireNonDefaultSecret)
                    throw new InvalidOperationException(message);
                warnings.Add(message);
            }
        }
        return warnings;
    }

    private static string? NullIfBlank(string? value) => string.IsNullOrWhiteSpace(value) ? null : value;

    private static double PositiveNumber(string? raw, double fallback) =>
        double.TryParse(raw, System.Globalization.NumberStyles.Float,
            System.Globalization.CultureInfo.InvariantCulture, out var value) && value > 0
            ? value
            : fallback;
}
