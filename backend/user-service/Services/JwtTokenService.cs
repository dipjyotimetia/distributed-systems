using System.IdentityModel.Tokens.Jwt;
using System.Security.Claims;
using System.Security.Cryptography;
using System.Text;
using Microsoft.IdentityModel.Tokens;

namespace UserServiceDotnet.Services;

/// <summary>
/// Issues and validates HS256 access tokens. Tokens carry a <c>kid</c> header derived from the
/// signing secret (see <see cref="KeyId"/>), so a verifier holding a current and a previous
/// secret can pick the right one. Tokens are always signed with the current secret.
/// </summary>
public class JwtTokenService
{
    private readonly SymmetricSecurityKey _signingKey;
    private readonly SymmetricSecurityKey[] _validationKeys;
    private readonly TimeSpan _accessTtl;

    public JwtTokenService(AuthOptions options)
    {
        _accessTtl = options.AccessTokenTtl;
        _signingKey = BuildKey(options.Secret);

        var keys = new List<SymmetricSecurityKey> { _signingKey };
        if (!string.IsNullOrEmpty(options.PreviousSecret) && options.PreviousSecret != options.Secret)
            keys.Add(BuildKey(options.PreviousSecret));
        _validationKeys = keys.ToArray();
    }

    public TimeSpan AccessTokenTtl => _accessTtl;

    /// <summary>
    /// Key id for a secret: "k" plus the first 8 hex characters of its SHA-256. The gateway
    /// derives the same value, so no extra configuration has to be kept in sync.
    /// </summary>
    public static string KeyId(string secret)
    {
        var digest = SHA256.HashData(Encoding.UTF8.GetBytes(secret));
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

        var token = new JwtSecurityToken(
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
                ValidateIssuer = false,
                ValidateAudience = false,
                ClockSkew = TimeSpan.Zero
            }, out _);
        }
        catch
        {
            return null;
        }
    }

    private static SymmetricSecurityKey BuildKey(string secret) =>
        new(Encoding.UTF8.GetBytes(secret)) { KeyId = KeyId(secret) };
}
