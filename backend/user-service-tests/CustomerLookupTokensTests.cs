using System.IdentityModel.Tokens.Jwt;
using System.Security.Claims;
using System.Text;
using Microsoft.IdentityModel.Tokens;
using UserServiceDotnet.Services;
using Xunit;

namespace UserServiceDotnet.Tests;

public class CustomerLookupTokensTests
{
    private const string Secret = "customer-lookup-secret-at-least-32-bytes";
    private const string JwtSecret = "current-secret-that-is-at-least-32-bytes-long";

    private static string Bearer(string secret = Secret, string audience = CustomerLookupTokens.Audience,
        string subject = "7", int seconds = 60)
    {
        var key = new SymmetricSecurityKey(Encoding.UTF8.GetBytes(secret));
        var now = DateTime.UtcNow;
        var token = new JwtSecurityToken(CustomerLookupTokens.Issuer, audience, new[] { new Claim("sub", subject) },
            now.AddHours(-1), now.AddSeconds(seconds), new SigningCredentials(key, SecurityAlgorithms.HmacSha256));
        return "Bearer " + new JwtSecurityTokenHandler().WriteToken(token);
    }

    [Fact]
    public void AcceptsOnlyAFreshTokenForThatCustomer()
    {
        var tokens = new CustomerLookupTokens(Secret, JwtSecret);
        Assert.True(tokens.Allows(Bearer(), 7));
        Assert.False(tokens.Allows(Bearer(), 8));
        Assert.False(tokens.Allows(Bearer(secret: JwtSecret), 7));
        Assert.False(tokens.Allows(Bearer(audience: "banking-api"), 7));
        Assert.False(tokens.Allows(Bearer(seconds: -60), 7));
        Assert.False(tokens.Allows(Bearer(seconds: 3600), 7));
        Assert.False(tokens.Allows("Bearer nonsense", 7));
        Assert.False(tokens.Allows(null, 7));
    }

    [Fact]
    public void IsOffWithoutASecretAndRefusesAWeakOrSharedOne()
    {
        Assert.False(new CustomerLookupTokens(null, JwtSecret).Allows(Bearer(), 7));
        Assert.Throws<InvalidOperationException>(() => new CustomerLookupTokens("short", JwtSecret));
        Assert.Throws<InvalidOperationException>(() => new CustomerLookupTokens(JwtSecret, JwtSecret));
    }
}
