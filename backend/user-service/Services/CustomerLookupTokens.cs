using System.IdentityModel.Tokens.Jwt;
using System.Text;
using Microsoft.IdentityModel.Tokens;

namespace UserServiceDotnet.Services;

/// <summary>
/// Verifies the one-minute tokens transactions-service sends to read one customer's legal name. They are signed
/// with CUSTOMER_LOOKUP_SECRET, a key used for nothing else, and name the customer in <c>sub</c>, so a token for
/// one customer cannot read another. With no secret set the lookup is off.
/// </summary>
public sealed class CustomerLookupTokens
{
    public const string Issuer = "transactions-service";
    public const string Audience = "customer-lookup";
    private static readonly TimeSpan MaxLifetime = TimeSpan.FromMinutes(2);

    private readonly SymmetricSecurityKey? _key;

    public CustomerLookupTokens(string? secret, string jwtSecret)
    {
        if (string.IsNullOrWhiteSpace(secret))
            return;
        if (Encoding.UTF8.GetByteCount(secret) < AuthOptions.MinSecretBytes)
            throw new InvalidOperationException(
                $"CUSTOMER_LOOKUP_SECRET must be at least {AuthOptions.MinSecretBytes} bytes long");
        if (secret == jwtSecret)
            throw new InvalidOperationException("CUSTOMER_LOOKUP_SECRET must differ from JWT_SECRET");
        _key = new SymmetricSecurityKey(Encoding.UTF8.GetBytes(secret));
    }

    public bool Allows(string? authorization, long customerId)
    {
        const string scheme = "Bearer ";
        if (_key == null || authorization == null || !authorization.StartsWith(scheme, StringComparison.Ordinal))
            return false;
        try
        {
            var handler = new JwtSecurityTokenHandler { MapInboundClaims = false };
            handler.ValidateToken(authorization[scheme.Length..], new TokenValidationParameters
            {
                ValidateIssuerSigningKey = true,
                IssuerSigningKey = _key,
                ValidAlgorithms = new[] { SecurityAlgorithms.HmacSha256 },
                ValidIssuer = Issuer,
                ValidAudience = Audience,
                RequireExpirationTime = true,
                ClockSkew = TimeSpan.FromSeconds(10)
            }, out var token);
            var jwt = (JwtSecurityToken)token;
            return jwt.ValidTo - DateTime.UtcNow <= MaxLifetime && jwt.Subject == customerId.ToString();
        }
        catch (Exception ex) when (ex is SecurityTokenException or ArgumentException)
        {
            return false;
        }
    }
}
