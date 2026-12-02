using System.Security.Cryptography;
using System.Text;
using Microsoft.EntityFrameworkCore;
using UserServiceDotnet.Data;
using UserServiceDotnet.Models;

namespace UserServiceDotnet.Services;

public sealed record IssuedRefreshToken(string Token, DateTime ExpiresAt);

public enum RotationStatus
{
    Rotated,
    /// <summary>Unknown, expired or revoked token (or its user is gone).</summary>
    Invalid,
    /// <summary>A token that was already exchanged was presented again; its whole family is now revoked.</summary>
    ReuseDetected
}

public sealed record RotationResult(RotationStatus Status, User? User = null, IssuedRefreshToken? Token = null);

public enum ReuseVerdict
{
    /// <summary>Not a usable token and not evidence of theft: unknown, revoked or expired unused.</summary>
    Invalid,
    /// <summary>An exchanged token presented again after the grace period: assume theft.</summary>
    Reuse,
    /// <summary>An exchanged token presented again within the grace period: a duplicate request.</summary>
    Grace
}

/// <summary>The pure rules of rotation, separate from the database so they can be unit tested.</summary>
public static class RefreshPolicy
{
    /// <summary>What a token whose claim failed (it was not usable as-is) turns out to be.</summary>
    public static ReuseVerdict Classify(RefreshToken? existing, DateTime now, TimeSpan grace)
    {
        if (existing == null || existing.RevokedAt != null || existing.UsedAt == null)
            return ReuseVerdict.Invalid;

        var withinGrace = now - existing.UsedAt.Value <= grace && existing.ExpiresAt > now;
        return withinGrace ? ReuseVerdict.Grace : ReuseVerdict.Reuse;
    }

    /// <summary>A refresh token lives for the TTL but never past the family's absolute session cap.</summary>
    public static DateTime NextExpiry(DateTime now, TimeSpan ttl, DateTime familyCreatedAt, TimeSpan maxSessionAge)
    {
        var byTtl = now.Add(ttl);
        var byCap = familyCreatedAt.Add(maxSessionAge);
        return byTtl < byCap ? byTtl : byCap;
    }
}

/// <summary>Generation and hashing of opaque refresh tokens. Only the hash is ever stored.</summary>
public static class RefreshTokenCodec
{
    public static string Generate()
    {
        var bytes = RandomNumberGenerator.GetBytes(32);
        return Convert.ToBase64String(bytes).TrimEnd('=').Replace('+', '-').Replace('/', '_');
    }

    public static string Hash(string token) =>
        Convert.ToHexString(SHA256.HashData(Encoding.UTF8.GetBytes(token))).ToLowerInvariant();
}

/// <summary>
/// Refresh-token lifecycle: issue at login, rotate on every use, revoke on logout, and
/// revoke the whole family when a rotated token is presented again after the grace period.
/// </summary>
public class RefreshTokenService
{
    private readonly AppDbContext _db;
    private readonly AuthOptions _options;
    private readonly ILogger<RefreshTokenService> _logger;

    public RefreshTokenService(AppDbContext db, AuthOptions options, ILogger<RefreshTokenService> logger)
    {
        _db = db;
        _options = options;
        _logger = logger;
    }

    /// <summary>Starts a new family (one per login).</summary>
    public async Task<IssuedRefreshToken> IssueAsync(long userId)
    {
        var now = DateTime.UtcNow;
        var (row, issued) = Create(userId, Guid.NewGuid(), now, now);
        _db.RefreshTokens.Add(row);
        await _db.SaveChangesAsync();
        return issued;
    }

    /// <summary>
    /// Exchanges a refresh token for a successor in the same family. The token is claimed with a
    /// single conditional UPDATE, so two concurrent requests with the same token cannot both win
    /// the claim. The loser is a duplicate request if it arrives within the reuse grace period (it
    /// gets a sibling token in the same family) and a replay otherwise (the family is revoked).
    /// Only hashes are stored, so the first successor cannot be handed out a second time.
    /// </summary>
    public async Task<RotationResult> RotateAsync(string presented)
    {
        var hash = RefreshTokenCodec.Hash(presented);
        var now = DateTime.UtcNow;

        await using (var tx = await _db.Database.BeginTransactionAsync())
        {
            var claimed = await _db.Database.ExecuteSqlInterpolatedAsync($@"
                UPDATE user_service.refresh_tokens
                SET used_at = {now}
                WHERE token_hash = {hash}
                  AND used_at IS NULL
                  AND revoked_at IS NULL
                  AND expires_at > {now}");

            if (claimed == 1)
            {
                var current = await _db.RefreshTokens.AsNoTracking().SingleAsync(t => t.TokenHash == hash);
                var user = await _db.Users.AsNoTracking().FirstOrDefaultAsync(u => u.Id == current.UserId);
                if (user == null)
                {
                    await tx.RollbackAsync();
                    return new RotationResult(RotationStatus.Invalid);
                }

                var (row, issued) = Create(current.UserId, current.FamilyId, current.FamilyCreatedAt, now);
                _db.RefreshTokens.Add(row);
                await _db.SaveChangesAsync();
                await _db.Database.ExecuteSqlInterpolatedAsync($@"
                    UPDATE user_service.refresh_tokens SET replaced_by_id = {row.Id} WHERE id = {current.Id}");
                await tx.CommitAsync();
                return new RotationResult(RotationStatus.Rotated, user, issued);
            }

            await tx.RollbackAsync();
        }

        var existing = await _db.RefreshTokens.AsNoTracking().FirstOrDefaultAsync(t => t.TokenHash == hash);
        switch (RefreshPolicy.Classify(existing, now, _options.ReuseGrace))
        {
            case ReuseVerdict.Grace:
            {
                var user = await _db.Users.AsNoTracking().FirstOrDefaultAsync(u => u.Id == existing!.UserId);
                if (user == null)
                    return new RotationResult(RotationStatus.Invalid);
                _logger.LogInformation(
                    "Refresh token for user {UserId} presented again within the grace period; issuing a sibling in family {FamilyId}",
                    existing!.UserId, existing.FamilyId);
                var (row, issued) = Create(existing.UserId, existing.FamilyId, existing.FamilyCreatedAt, now);
                _db.RefreshTokens.Add(row);
                await _db.SaveChangesAsync();
                return new RotationResult(RotationStatus.Rotated, user, issued);
            }
            case ReuseVerdict.Reuse:
                _logger.LogWarning(
                    "Refresh token reuse detected for user {UserId}; revoking token family {FamilyId}",
                    existing!.UserId, existing.FamilyId);
                await RevokeFamilyAsync(existing.FamilyId, now);
                return new RotationResult(RotationStatus.ReuseDetected);
            default:
                return new RotationResult(RotationStatus.Invalid);
        }
    }

    /// <summary>Logout: revokes the family of the presented token. Unknown tokens are ignored.</summary>
    public async Task RevokeAsync(string presented)
    {
        var hash = RefreshTokenCodec.Hash(presented);
        var now = DateTime.UtcNow;
        await _db.Database.ExecuteSqlInterpolatedAsync($@"
            UPDATE user_service.refresh_tokens
            SET revoked_at = {now}
            WHERE revoked_at IS NULL
              AND family_id IN (SELECT family_id FROM user_service.refresh_tokens WHERE token_hash = {hash})");
    }

    /// <summary>Deletes tokens that expired more than a day ago and old login failures.</summary>
    public async Task PruneAsync()
    {
        var cutoff = DateTime.UtcNow.AddDays(-1);
        await _db.Database.ExecuteSqlInterpolatedAsync($@"
            DELETE FROM user_service.refresh_tokens WHERE expires_at < {cutoff}");
        await _db.Database.ExecuteSqlInterpolatedAsync($@"
            DELETE FROM user_service.login_failures WHERE attempted_at < {cutoff}");
    }

    private async Task RevokeFamilyAsync(Guid familyId, DateTime now)
    {
        await _db.Database.ExecuteSqlInterpolatedAsync($@"
            UPDATE user_service.refresh_tokens
            SET revoked_at = {now}
            WHERE family_id = {familyId} AND revoked_at IS NULL");
    }

    private (RefreshToken Row, IssuedRefreshToken Issued) Create(
        long userId, Guid familyId, DateTime familyCreatedAt, DateTime now)
    {
        var token = RefreshTokenCodec.Generate();
        var expiresAt = RefreshPolicy.NextExpiry(now, _options.RefreshTokenTtl, familyCreatedAt, _options.MaxSessionAge);
        var row = new RefreshToken
        {
            UserId = userId,
            FamilyId = familyId,
            FamilyCreatedAt = familyCreatedAt,
            TokenHash = RefreshTokenCodec.Hash(token),
            CreatedAt = now,
            ExpiresAt = expiresAt
        };
        return (row, new IssuedRefreshToken(token, expiresAt));
    }
}
