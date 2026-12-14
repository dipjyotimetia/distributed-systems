using System.Security.Claims;
using Microsoft.EntityFrameworkCore;
using UserServiceDotnet.Data;
using UserServiceDotnet.Models;

namespace UserServiceDotnet.Services;

/// <summary>Result of a login or refresh: a short-lived access token plus the current refresh token.</summary>
public sealed record SessionTokens(
    User User,
    string AccessToken,
    DateTime AccessTokenExpiresAt,
    string RefreshToken,
    DateTime RefreshTokenExpiresAt);

public class UserService
{
    // A valid hash of a random value, at the default work factor, used only to spend the same time
    // on unknown accounts as on real ones. No password matches it in practice.
    private static readonly string DummyPasswordHash =
        BCrypt.Net.BCrypt.HashPassword(Convert.ToBase64String(System.Security.Cryptography.RandomNumberGenerator.GetBytes(24)));

    private readonly AppDbContext _db;
    private readonly IdentityVerificationService _idVerification;
    private readonly ILogger<UserService> _logger;
    private readonly JwtTokenService _tokens;
    private readonly RefreshTokenService _refreshTokens;
    private readonly LoginThrottle _throttle;

    public UserService(
        AppDbContext db,
        IdentityVerificationService idVerification,
        ILogger<UserService> logger,
        JwtTokenService tokens,
        RefreshTokenService refreshTokens,
        LoginThrottle throttle)
    {
        _db = db;
        _idVerification = idVerification;
        _logger = logger;
        _tokens = tokens;
        _refreshTokens = refreshTokens;
        _throttle = throttle;
    }

    public async Task<User> RegisterUser(string username, string email, string password)
    {
        _logger.LogInformation("Registering new user: {Username}", username);

        if (await _db.Users.AnyAsync(u => u.Username == username))
            throw new InvalidOperationException("Username already exists");

        if (await _db.Users.AnyAsync(u => u.Email == email))
            throw new InvalidOperationException("Email already exists");

        var user = new User
        {
            Username = username,
            Email = email,
            PasswordHash = BCrypt.Net.BCrypt.HashPassword(password),
            Roles = "USER",
            CreatedAt = DateTime.UtcNow
        };

        _db.Users.Add(user);
        await _db.SaveChangesAsync();
        _logger.LogInformation("User registered successfully: {Username}", username);

        // Advisory and off unless provider URLs are configured. The returned task logs its own
        // failures and never faults, so registration does not wait for it.
        _ = _idVerification.VerifyIdentityAsync(user.Email, user.Id);

        return user;
    }

    public async Task<SessionTokens> Authenticate(string usernameOrEmail, string password)
    {
        _logger.LogInformation("Authenticating user: {UsernameOrEmail}", usernameOrEmail);

        // Throws TooManyLoginAttemptsException once the per-account failure limit is reached.
        await _throttle.EnsureAllowedAsync(usernameOrEmail);

        var user = await _db.Users
            .FirstOrDefaultAsync(u => u.Username == usernameOrEmail || u.Email == usernameOrEmail);

        // Always run one bcrypt verification, against a dummy hash when the user does not exist,
        // so response time does not reveal whether an account exists.
        var passwordOk = BCrypt.Net.BCrypt.Verify(password, user?.PasswordHash ?? DummyPasswordHash);
        if (user == null || !passwordOk)
        {
            _logger.LogError("Invalid credentials for: {UsernameOrEmail}", usernameOrEmail);
            await _throttle.RecordFailureAsync(usernameOrEmail);
            throw new InvalidOperationException("Invalid credentials");
        }

        await _throttle.ClearAsync(usernameOrEmail);

        user.LastLoginAt = DateTime.UtcNow;
        await _db.SaveChangesAsync();

        var refresh = await _refreshTokens.IssueAsync(user.Id);
        _logger.LogInformation("User authenticated successfully: {Username}", user.Username);
        return BuildSession(user, refresh);
    }

    /// <summary>
    /// Rotates the refresh token and mints a new access token. Throws "Invalid refresh token"
    /// for unknown, expired, revoked or replayed tokens (a replay also revokes its family).
    /// </summary>
    public async Task<SessionTokens> Refresh(string refreshToken)
    {
        var result = await _refreshTokens.RotateAsync(refreshToken);
        if (result.Status != RotationStatus.Rotated || result.User == null || result.Token == null)
            throw new InvalidOperationException("Invalid refresh token");

        return BuildSession(result.User, result.Token);
    }

    public Task Logout(string refreshToken) => _refreshTokens.RevokeAsync(refreshToken);

    private SessionTokens BuildSession(User user, IssuedRefreshToken refresh)
    {
        var (accessToken, expiresAt) = _tokens.GenerateToken(user.Username, user.Id, user.Roles);
        return new SessionTokens(user, accessToken, expiresAt, refresh.Token, refresh.ExpiresAt);
    }

    public async Task<User> GetProfile(string username)
    {
        _logger.LogInformation("Getting profile for user: {Username}", username);

        var user = await _db.Users.FirstOrDefaultAsync(u => u.Username == username);
        if (user == null)
            throw new InvalidOperationException("User not found");

        return user;
    }

    public async Task<User> UpdateProfile(string username, ProfilePatch patch)
    {
        var user = await GetProfile(username);
        ProfileRules.Apply(user, patch);
        user.UpdatedAt = DateTime.UtcNow;
        await _db.SaveChangesAsync();
        return user;
    }

    public async Task<bool> UsernameExists(string username) =>
        await _db.Users.AnyAsync(u => u.Username == username);

    public async Task<bool> EmailExists(string email) =>
        await _db.Users.AnyAsync(u => u.Email == email);

    public ClaimsPrincipal? ValidateToken(string token) => _tokens.ValidateToken(token);
}
