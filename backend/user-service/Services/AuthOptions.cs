namespace UserServiceDotnet.Services;

/// <summary>
/// Token settings read from configuration (environment variables in Compose and Kubernetes):
/// JWT_SECRET, JWT_SECRET_PREVIOUS (optional, verify-only), ACCESS_TOKEN_TTL_MINUTES (default 15)
/// and REFRESH_TOKEN_TTL_DAYS (default 7).
/// </summary>
public sealed class AuthOptions
{
    public const string DefaultSecret = "local-jwt-secret-key-for-banking-app";

    public string Secret { get; init; } = DefaultSecret;

    /// <summary>The key that signed tokens before the last rotation. Never used to sign.</summary>
    public string? PreviousSecret { get; init; }

    public TimeSpan AccessTokenTtl { get; init; } = TimeSpan.FromMinutes(15);

    public TimeSpan RefreshTokenTtl { get; init; } = TimeSpan.FromDays(7);

    public static AuthOptions From(IConfiguration configuration)
    {
        var previous = configuration["JWT_SECRET_PREVIOUS"];
        return new AuthOptions
        {
            Secret = configuration["JWT_SECRET"] ?? DefaultSecret,
            PreviousSecret = string.IsNullOrWhiteSpace(previous) ? null : previous,
            AccessTokenTtl = TimeSpan.FromMinutes(PositiveNumber(configuration["ACCESS_TOKEN_TTL_MINUTES"], 15)),
            RefreshTokenTtl = TimeSpan.FromDays(PositiveNumber(configuration["REFRESH_TOKEN_TTL_DAYS"], 7)),
        };
    }

    private static double PositiveNumber(string? raw, double fallback) =>
        double.TryParse(raw, System.Globalization.NumberStyles.Float,
            System.Globalization.CultureInfo.InvariantCulture, out var value) && value > 0
            ? value
            : fallback;
}
