using Microsoft.Extensions.Configuration;
using UserServiceDotnet.Services;
using Xunit;

namespace UserServiceDotnet.Tests;

public class AuthOptionsTests
{
    private static AuthOptions From(params (string Key, string? Value)[] values) =>
        AuthOptions.From(new ConfigurationBuilder()
            .AddInMemoryCollection(values.Select(v => new KeyValuePair<string, string?>(v.Key, v.Value)))
            .Build());

    [Fact]
    public void DefaultsMatchTheDocumentedValues()
    {
        var options = From();
        Assert.Equal(TimeSpan.FromMinutes(15), options.AccessTokenTtl);
        Assert.Equal(TimeSpan.FromDays(7), options.RefreshTokenTtl);
        Assert.Equal(TimeSpan.FromDays(30), options.MaxSessionAge);
        Assert.Equal(TimeSpan.FromSeconds(10), options.ReuseGrace);
        Assert.Equal("banking-user-service", options.Issuer);
        Assert.Equal("banking-api", options.Audience);
        Assert.Equal(10, options.LoginFailureLimit);
        Assert.Equal(TimeSpan.FromMinutes(15), options.LoginFailureWindow);
    }

    [Fact]
    public void SettingsComeFromConfigurationAndBadValuesFallBack()
    {
        var options = From(("ACCESS_TOKEN_TTL_MINUTES", "5"), ("REFRESH_TOKEN_TTL_DAYS", "-1"),
            ("JWT_KID", "k1"), ("JWT_SECRET_PREVIOUS", " "));
        Assert.Equal(TimeSpan.FromMinutes(5), options.AccessTokenTtl);
        Assert.Equal(TimeSpan.FromDays(7), options.RefreshTokenTtl);
        Assert.Equal("k1", options.Kid);
        Assert.Null(options.PreviousSecret);
    }

    [Fact]
    public void ShortSecretsAreRefused()
    {
        Assert.Throws<InvalidOperationException>(() => From(("JWT_SECRET", "too-short")).Validate());
        Assert.Throws<InvalidOperationException>(() => From(
            ("JWT_SECRET", "a-secret-that-is-comfortably-longer-than-32-bytes"),
            ("JWT_SECRET_PREVIOUS", "short")).Validate());
    }

    [Fact]
    public void DemoSecretsWarnUnlessNonDefaultIsRequired()
    {
        var demo = "banking-app-super-secret-key-change-this-in-production-256-bit";
        Assert.Single(From(("JWT_SECRET", demo)).Validate());
        Assert.Throws<InvalidOperationException>(() =>
            From(("JWT_SECRET", demo), ("JWT_REQUIRE_NON_DEFAULT_SECRET", "true")).Validate());
        Assert.Empty(From(("JWT_SECRET", "a-secret-that-is-comfortably-longer-than-32-bytes"),
            ("JWT_REQUIRE_NON_DEFAULT_SECRET", "true")).Validate());
    }

    [Fact]
    public void AMissingSecretIsRefused()
    {
        Assert.Throws<InvalidOperationException>(() => From().Validate());
        Assert.Throws<InvalidOperationException>(() => From(("JWT_SECRET", "  ")).Validate());
    }

    [Fact]
    public void IssuerAndAudienceComeFromConfiguration()
    {
        var options = From(("JWT_ISSUER", "issuer-x"), ("JWT_AUDIENCE", "aud-x"), ("JWT_SECRET", " "));
        Assert.Equal("issuer-x", options.Issuer);
        Assert.Equal("aud-x", options.Audience);
        var blank = From(("JWT_ISSUER", " "));
        Assert.Equal(AuthOptions.DefaultIssuer, blank.Issuer);
    }
}
