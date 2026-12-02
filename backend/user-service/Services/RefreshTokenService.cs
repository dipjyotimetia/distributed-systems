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
/// revoke the whole family when a rotated token is presented a second time.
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
        // Housekeeping: drop this user's long-expired tokens so the table does not grow forever.
        await _db.Database.ExecuteSqlInterpolatedAsync($@"
            DELETE FROM user_service.refresh_tokens
            WHERE user_id = {userId} AND expires_at < NOW() - INTERVAL '1 day'");

        var (row, issued) = Create(userId, Guid.NewGuid());
        _db.RefreshTokens.Add(row);
        await _db.SaveChangesAsync();
        return issued;
    }

    /// <summary>
    /// Exchanges a refresh token for a successor in the same family. The token is claimed with a
    /// single conditional UPDATE, so two concurrent requests with the same token cannot both win:
    /// the loser looks like a replay and revokes the family.
    /// </summary>
    public async Task<RotationResult> RotateAsync(string presented)
    {
        var hash = RefreshTokenCodec.Hash(presented);

        await using (var tx = await _db.Database.BeginTransactionAsync())
        {
            var claimed = await _db.Database.ExecuteSqlInterpolatedAsync($@"
                UPDATE user_service.refresh_tokens
                SET used_at = NOW()
                WHERE token_hash = {hash}
                  AND used_at IS NULL
                  AND revoked_at IS NULL
                  AND expires_at > NOW()");

            if (claimed == 1)
            {
                var current = await _db.RefreshTokens.AsNoTracking().SingleAsync(t => t.TokenHash == hash);
                var user = await _db.Users.AsNoTracking().FirstOrDefaultAsync(u => u.Id == current.UserId);
                if (user == null)
                {
                    await tx.RollbackAsync();
                    return new RotationResult(RotationStatus.Invalid);
                }

                var (row, issued) = Create(current.UserId, current.FamilyId);
                _db.RefreshTokens.Add(row);
                await _db.SaveChangesAsync();
                await tx.CommitAsync();
                return new RotationResult(RotationStatus.Rotated, user, issued);
            }

            await tx.RollbackAsync();
        }

        var existing = await _db.RefreshTokens.AsNoTracking().FirstOrDefaultAsync(t => t.TokenHash == hash);
        if (existing == null)
            return new RotationResult(RotationStatus.Invalid);

        if (existing.UsedAt != null)
        {
            _logger.LogWarning(
                "Refresh token reuse detected for user {UserId}; revoking token family {FamilyId}",
                existing.UserId, existing.FamilyId);
            await RevokeFamilyAsync(existing.FamilyId);
            return new RotationResult(RotationStatus.ReuseDetected);
        }

        return new RotationResult(RotationStatus.Invalid);
    }

    /// <summary>Logout: revokes the family of the presented token. Unknown tokens are ignored.</summary>
    public async Task RevokeAsync(string presented)
    {
        var hash = RefreshTokenCodec.Hash(presented);
        await _db.Database.ExecuteSqlInterpolatedAsync($@"
            UPDATE user_service.refresh_tokens
            SET revoked_at = NOW()
            WHERE revoked_at IS NULL
              AND family_id IN (SELECT family_id FROM user_service.refresh_tokens WHERE token_hash = {hash})");
    }

    private async Task RevokeFamilyAsync(Guid familyId)
    {
        await _db.Database.ExecuteSqlInterpolatedAsync($@"
            UPDATE user_service.refresh_tokens
            SET revoked_at = NOW()
            WHERE family_id = {familyId} AND revoked_at IS NULL");
    }

    private (RefreshToken Row, IssuedRefreshToken Issued) Create(long userId, Guid familyId)
    {
        var token = RefreshTokenCodec.Generate();
        var now = DateTime.UtcNow;
        var expiresAt = now.Add(_options.RefreshTokenTtl);
        var row = new RefreshToken
        {
            UserId = userId,
            FamilyId = familyId,
            TokenHash = RefreshTokenCodec.Hash(token),
            CreatedAt = now,
            ExpiresAt = expiresAt
        };
        return (row, new IssuedRefreshToken(token, expiresAt));
    }
}
