using Microsoft.Extensions.Configuration;
using System.IdentityModel.Tokens.Jwt;
using UserServiceDotnet.Services;
using Xunit;

namespace UserServiceDotnet.Tests;

public class TokenTests
{
    private const string Current = "current-secret-that-is-at-least-32-bytes-long";
    private const string Previous = "previous-secret-that-is-at-least-32-bytes-long";

    private static JwtTokenService Service(string secret, string? previous = null, double ttlMinutes = 15) =>
        new(new AuthOptions
        {
            Secret = secret,
            PreviousSecret = previous,
            AccessTokenTtl = TimeSpan.FromMinutes(ttlMinutes)
        });

    [Fact]
    public void TokensCarryAKidDerivedFromTheSecretAndTheConfiguredLifetime()
    {
        var (token, expiresAt) = Service(Current).GenerateToken("alice", 7, "USER");
        var jwt = new JwtSecurityTokenHandler().ReadJwtToken(token);

        Assert.Equal(JwtTokenService.KeyId(Current), jwt.Header.Kid);
        Assert.Equal("alice", jwt.Subject);
        Assert.Equal("7", jwt.Claims.First(c => c.Type == "userId").Value);
        Assert.Equal("banking-user-service", jwt.Issuer);
        Assert.Equal(new[] { "banking-api" }, jwt.Audiences);
        Assert.InRange((expiresAt - DateTime.UtcNow).TotalMinutes, 14.5, 15.0);
    }

    [Fact]
    public void KeyIdMatchesTheGatewayDerivation()
    {
        // "k" + first 8 hex characters of HMAC-SHA256(key = "secret", message = "jwt-kid");
        // the gateway's JwtUtilTest pins the same value.
        Assert.Equal("k0bbe6423", JwtTokenService.KeyId("secret"));
    }

    [Fact]
    public void ConfiguredKeyIdsOverrideTheDerivedOnes()
    {
        var service = new JwtTokenService(new AuthOptions { Secret = Current, Kid = "2026-12" });
        var jwt = new JwtSecurityTokenHandler().ReadJwtToken(service.GenerateToken("alice", 7, "USER").Token);
        Assert.Equal("2026-12", jwt.Header.Kid);
        Assert.NotNull(service.ValidateToken(service.GenerateToken("alice", 7, "USER").Token));
    }

    [Fact]
    public void AValidatorHoldingBothKeysAcceptsTokensFromEither()
    {
        var oldToken = Service(Previous).GenerateToken("alice", 7, "USER").Token;
        var newToken = Service(Current).GenerateToken("alice", 7, "USER").Token;
        var rotated = Service(Current, Previous);

        Assert.NotNull(rotated.ValidateToken(oldToken));
        Assert.NotNull(rotated.ValidateToken(newToken));
    }

    [Fact]
    public void AValidatorWithoutThePreviousKeyRejectsOldTokens()
    {
        var oldToken = Service(Previous).GenerateToken("alice", 7, "USER").Token;
        Assert.Null(Service(Current).ValidateToken(oldToken));
    }

    [Fact]
    public void ExpiredTokensAreRejected()
    {
        var (token, _) = Service(Current, ttlMinutes: -1).GenerateToken("alice", 7, "USER");
        Assert.Null(Service(Current).ValidateToken(token));
    }

    [Fact]
    public void RefreshTokensAreOpaqueUniqueAndHashedConsistently()
    {
        var a = RefreshTokenCodec.Generate();
        var b = RefreshTokenCodec.Generate();

        Assert.NotEqual(a, b);
        Assert.True(a.Length >= 43);
        Assert.DoesNotContain('=', a);
        Assert.Equal(64, RefreshTokenCodec.Hash(a).Length);
        Assert.Equal(RefreshTokenCodec.Hash(a), RefreshTokenCodec.Hash(a));
        Assert.NotEqual(RefreshTokenCodec.Hash(a), RefreshTokenCodec.Hash(b));
        Assert.DoesNotContain(a, RefreshTokenCodec.Hash(a));
    }

    [Fact]
    public void TokensFromAnotherIssuerOrAudienceAreRejected()
    {
        var otherIssuer = new JwtTokenService(new AuthOptions { Secret = Current, Issuer = "someone-else" })
            .GenerateToken("alice", 7, "USER").Token;
        var otherAudience = new JwtTokenService(new AuthOptions { Secret = Current, Audience = "openbanking-internal" })
            .GenerateToken("alice", 7, "USER").Token;

        Assert.Null(Service(Current).ValidateToken(otherIssuer));
        Assert.Null(Service(Current).ValidateToken(otherAudience));
        Assert.NotNull(Service(Current).ValidateToken(Service(Current).GenerateToken("alice", 7, "USER").Token));
    }

    [Theory]
    [InlineData("alice@example.com", "a***@example.com")]
    [InlineData("a@b.io", "a***@b.io")]
    [InlineData("no-at-sign", "***")]
    [InlineData("", "***")]
    [InlineData(null, "***")]
    public void EmailsAreMaskedForLogs(string? email, string expected)
    {
        Assert.Equal(expected, IdentityVerificationService.MaskEmail(email));
    }

    [Fact]
    public void IdentityVerificationIsOffWithoutExplicitProviderUrls()
    {
        var config = new ConfigurationBuilder()
            .AddInMemoryCollection(new Dictionary<string, string?> { ["SOCURE_API_KEY"] = "key" })
            .Build();
        var service = new IdentityVerificationService(new HttpClient(),
            Microsoft.Extensions.Logging.Abstractions.NullLogger<IdentityVerificationService>.Instance, config);

        Assert.False(service.Enabled);
        Assert.True(service.VerifyIdentityAsync("alice@example.com", 7).IsCompletedSuccessfully);
    }
}
