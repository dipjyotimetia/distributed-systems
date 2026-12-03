using UserServiceDotnet.Models;
using UserServiceDotnet.Services;
using Xunit;

namespace UserServiceDotnet.Tests;

public class RefreshPolicyTests
{
    private static readonly DateTime Now = new(2026, 12, 2, 12, 0, 0, DateTimeKind.Utc);
    private static readonly TimeSpan Grace = TimeSpan.FromSeconds(30);

    private static RefreshToken Token(DateTime? usedAt = null, DateTime? revokedAt = null, TimeSpan? expiresIn = null) => new()
    {
        UsedAt = usedAt,
        RevokedAt = revokedAt,
        ExpiresAt = Now + (expiresIn ?? TimeSpan.FromDays(1))
    };

    [Fact]
    public void AnUnknownTokenIsInvalid()
    {
        Assert.Equal(ReuseVerdict.Invalid, RefreshPolicy.Classify(null, Now, Grace));
    }

    [Fact]
    public void AnUnusedTokenThatFailedTheClaimIsInvalidNotTheft()
    {
        // The claim only fails for an unused token when it is revoked or expired.
        Assert.Equal(ReuseVerdict.Invalid, RefreshPolicy.Classify(Token(), Now, Grace));
        Assert.Equal(ReuseVerdict.Invalid, RefreshPolicy.Classify(Token(revokedAt: Now), Now, Grace));
    }

    [Fact]
    public void ARevokedFamilyStaysInvalidEvenForUsedTokens()
    {
        var token = Token(usedAt: Now.AddSeconds(-1), revokedAt: Now);
        Assert.Equal(ReuseVerdict.Invalid, RefreshPolicy.Classify(token, Now, Grace));
    }

    [Fact]
    public void AUsedTokenPresentedAgainWithinTheGraceIsADuplicateRequest()
    {
        Assert.Equal(ReuseVerdict.Grace, RefreshPolicy.Classify(Token(usedAt: Now.AddSeconds(-5)), Now, Grace));
        Assert.Equal(ReuseVerdict.Grace, RefreshPolicy.Classify(Token(usedAt: Now - Grace), Now, Grace));
    }

    [Fact]
    public void AUsedTokenPresentedAgainAfterTheGraceIsReuse()
    {
        Assert.Equal(ReuseVerdict.Reuse, RefreshPolicy.Classify(Token(usedAt: Now.AddSeconds(-31)), Now, Grace));
        Assert.Equal(ReuseVerdict.Reuse, RefreshPolicy.Classify(Token(usedAt: Now.AddDays(-2)), Now, Grace));
    }

    [Fact]
    public void AnExpiredTokenIsNeverGivenAGraceSibling()
    {
        var expired = Token(usedAt: Now.AddSeconds(-5), expiresIn: TimeSpan.FromSeconds(-1));
        Assert.Equal(ReuseVerdict.Reuse, RefreshPolicy.Classify(expired, Now, Grace));
    }

    [Fact]
    public void ExpiryIsTheTtlUnlessTheSessionCapComesFirst()
    {
        var ttl = TimeSpan.FromDays(7);
        var cap = TimeSpan.FromDays(30);

        Assert.Equal(Now + ttl, RefreshPolicy.NextExpiry(Now, ttl, Now, cap));
        Assert.Equal(Now + ttl, RefreshPolicy.NextExpiry(Now, ttl, Now.AddDays(-10), cap));

        var nearCap = Now.AddDays(-28);
        Assert.Equal(nearCap + cap, RefreshPolicy.NextExpiry(Now, ttl, nearCap, cap));
    }
}
