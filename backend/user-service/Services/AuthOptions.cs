using System.Text;

namespace UserServiceDotnet.Services;

/// <summary>
/// Token settings read from configuration (environment variables in Compose and Kubernetes):
/// JWT_SECRET (required, no default), JWT_SECRET_PREVIOUS (optional, verify-only), JWT_KID /
/// JWT_KID_PREVIOUS (optional overrides of the derived key ids), JWT_ISSUER (banking-user-service),
/// JWT_AUDIENCE (banking-api), ACCESS_TOKEN_TTL_MINUTES (15), REFRESH_TOKEN_TTL_DAYS (7),
/// REFRESH_MAX_SESSION_DAYS (30, absolute cap on a refresh-token family), REFRESH_REUSE_GRACE_SECONDS
/// (10), LOGIN_FAILURE_LIMIT (10) and LOGIN_FAILURE_WINDOW_MINUTES (15).
/// </summary>
public sealed class AuthOptions
{
    public const int MinSecretBytes = 32;
    public const string DefaultIssuer = "banking-user-service";
    public const string DefaultAudience = "banking-api";

    // Demo secrets published in this repository (compose, Kubernetes base, old service defaults).
    private static readonly string[] KnownDefaultSecrets =
    {
        "local-jwt-secret-key-for-banking-app",
        "banking-app-super-secret-key-change-this-in-production-256-bit",
    };

    /// <summary>HS256 signing secret (JWT_SECRET). There is no default: <see cref="Validate"/> refuses an empty one.</summary>
    public string Secret { get; init; } = "";

    /// <summary>The <c>iss</c> claim stamped on, and required of, every access token.</summary>
    public string Issuer { get; init; } = DefaultIssuer;

    /// <summary>The <c>aud</c> claim stamped on, and required of, every access token.</summary>
    public string Audience { get; init; } = DefaultAudience;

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
    public TimeSpan ReuseGrace { get; init; } = TimeSpan.FromSeconds(10);

    public int LoginFailureLimit { get; init; } = 10;

    public TimeSpan LoginFailureWindow { get; init; } = TimeSpan.FromMinutes(15);

    public static AuthOptions From(IConfiguration configuration)
    {
        return new AuthOptions
        {
            Secret = configuration["JWT_SECRET"] ?? "",
            Issuer = NullIfBlank(configuration["JWT_ISSUER"])?.Trim() ?? DefaultIssuer,
            Audience = NullIfBlank(configuration["JWT_AUDIENCE"])?.Trim() ?? DefaultAudience,
            PreviousSecret = NullIfBlank(configuration["JWT_SECRET_PREVIOUS"]),
            Kid = NullIfBlank(configuration["JWT_KID"]),
            PreviousKid = NullIfBlank(configuration["JWT_KID_PREVIOUS"]),
            RequireNonDefaultSecret = string.Equals(configuration["JWT_REQUIRE_NON_DEFAULT_SECRET"], "true",
                StringComparison.OrdinalIgnoreCase),
            AccessTokenTtl = TimeSpan.FromMinutes(PositiveNumber(configuration["ACCESS_TOKEN_TTL_MINUTES"], 15)),
            RefreshTokenTtl = TimeSpan.FromDays(PositiveNumber(configuration["REFRESH_TOKEN_TTL_DAYS"], 7)),
            MaxSessionAge = TimeSpan.FromDays(PositiveNumber(configuration["REFRESH_MAX_SESSION_DAYS"], 30)),
            ReuseGrace = TimeSpan.FromSeconds(PositiveNumber(configuration["REFRESH_REUSE_GRACE_SECONDS"], 10)),
            LoginFailureLimit = (int)PositiveNumber(configuration["LOGIN_FAILURE_LIMIT"], 10),
            LoginFailureWindow = TimeSpan.FromMinutes(PositiveNumber(configuration["LOGIN_FAILURE_WINDOW_MINUTES"], 15)),
        };
    }

    /// <summary>
    /// Throws when JWT_SECRET is missing or a secret is too short to be an HS256 key. Returns
    /// warnings (not errors) for the published demo secrets, which Compose still uses; set
    /// JWT_REQUIRE_NON_DEFAULT_SECRET=true in any real deployment to make them fatal.
    /// </summary>
    public IReadOnlyList<string> Validate()
    {
        if (string.IsNullOrWhiteSpace(Secret))
            throw new InvalidOperationException("JWT_SECRET is required");
        if (string.IsNullOrWhiteSpace(Issuer) || string.IsNullOrWhiteSpace(Audience))
            throw new InvalidOperationException("JWT_ISSUER and JWT_AUDIENCE must not be blank");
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
