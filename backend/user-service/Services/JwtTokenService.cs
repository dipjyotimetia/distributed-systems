using System.IdentityModel.Tokens.Jwt;
using System.Security.Claims;
using System.Security.Cryptography;
using System.Text;
using Microsoft.IdentityModel.Tokens;

namespace UserServiceDotnet.Services;

/// <summary>
/// Issues and validates HS256 access tokens. Tokens carry a <c>kid</c> header derived from the
/// signing secret (see <see cref="KeyId"/>), so a verifier holding a current and a previous
/// secret can pick the right one. Tokens are always signed with the current secret and carry the
/// configured <c>iss</c> (JWT_ISSUER) and <c>aud</c> (JWT_AUDIENCE), which validation requires.
/// </summary>
public class JwtTokenService
{
    private readonly SymmetricSecurityKey _signingKey;
    private readonly SymmetricSecurityKey[] _validationKeys;
    private readonly TimeSpan _accessTtl;
    private readonly string _issuer;
    private readonly string _audience;

    public JwtTokenService(AuthOptions options)
    {
        _accessTtl = options.AccessTokenTtl;
        _issuer = options.Issuer;
        _audience = options.Audience;
        _signingKey = BuildKey(options.Secret, options.Kid);

        var keys = new List<SymmetricSecurityKey> { _signingKey };
        if (!string.IsNullOrEmpty(options.PreviousSecret) && options.PreviousSecret != options.Secret)
            keys.Add(BuildKey(options.PreviousSecret, options.PreviousKid));
        _validationKeys = keys.ToArray();
    }

    public TimeSpan AccessTokenTtl => _accessTtl;

    /// <summary>
    /// Default key id for a secret: "k" plus the first 8 hex characters of
    /// HMAC-SHA256(key = secret, message = "jwt-kid"). It is a keyed hash, so the id does not
    /// leak a plain hash of the secret. The gateway derives the same value; set JWT_KID (and
    /// JWT_KID_PREVIOUS) on both sides to use fixed ids instead.
    /// </summary>
    public static string KeyId(string secret)
    {
        var digest = HMACSHA256.HashData(Encoding.UTF8.GetBytes(secret), Encoding.UTF8.GetBytes("jwt-kid"));
        return "k" + Convert.ToHexString(digest)[..8].ToLowerInvariant();
    }

    public (string Token, DateTime ExpiresAt) GenerateToken(string username, long userId, string roles)
    {
        var credentials = new SigningCredentials(_signingKey, SecurityAlgorithms.HmacSha256);
        var expiresAt = DateTime.UtcNow.Add(_accessTtl);

        var claims = new[]
        {
            new Claim(JwtRegisteredClaimNames.Sub, username),
            new Claim(JwtRegisteredClaimNames.Jti, Guid.NewGuid().ToString("N")),
            new Claim("userId", userId.ToString()),
            new Claim("roles", roles)
        };

        // iss/aud are checked by this service and the gateway; downstream services ignore them.
        var token = new JwtSecurityToken(
            issuer: _issuer,
            audience: _audience,
            claims: claims,
            expires: expiresAt,
            signingCredentials: credentials);

        return (new JwtSecurityTokenHandler().WriteToken(token), expiresAt);
    }

    public ClaimsPrincipal? ValidateToken(string token)
    {
        var handler = new JwtSecurityTokenHandler();
        try
        {
            return handler.ValidateToken(token, new TokenValidationParameters
            {
                ValidateIssuerSigningKey = true,
                IssuerSigningKeys = _validationKeys,
                ValidAlgorithms = new[] { SecurityAlgorithms.HmacSha256 },
                ValidateIssuer = true,
                ValidIssuer = _issuer,
                ValidateAudience = true,
                ValidAudience = _audience,
                ClockSkew = TimeSpan.Zero
            }, out _);
        }
        catch
        {
            return null;
        }
    }

    private static SymmetricSecurityKey BuildKey(string secret, string? kid) =>
        new(Encoding.UTF8.GetBytes(secret)) { KeyId = kid ?? KeyId(secret) };
}
