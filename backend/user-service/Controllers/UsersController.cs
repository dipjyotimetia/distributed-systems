using System.Security.Claims;
using Microsoft.AspNetCore.Mvc;
using UserServiceDotnet.Generated.Controllers;
using UserServiceDotnet.Generated.Models;
using UserServiceDotnet.Services;

namespace UserServiceDotnet.Controllers;

public class UsersController : UsersApiController
{
    private readonly UserService _userService;
    private readonly ILogger<UsersController> _logger;

    public UsersController(UserService userService, ILogger<UsersController> logger)
    {
        _userService = userService;
        _logger = logger;
    }

    public override async Task<IActionResult> Register(RegisterRequest request)
    {
        var problems = RegistrationValidator.Validate(request.Username, request.Email, request.Password);
        if (problems.Count > 0)
            return BadRequest(ContractError(string.Join("; ", problems)));

        try
        {
            _logger.LogInformation("Registration request for username: {Username}", request.Username);

            var user = await _userService.RegisterUser(request.Username, request.Email, request.Password);

            return StatusCode(201, ContractUser(user));
        }
        catch (InvalidOperationException ex) when (ex.Message.Contains("already exists"))
        {
            _logger.LogWarning("Registration conflict: {Message}", ex.Message);
            return Conflict(ContractError(ex.Message));
        }
        catch (Exception ex)
        {
            _logger.LogError(ex, "Registration failed unexpectedly");
            return StatusCode(500, ContractError("Registration failed"));
        }
    }

    public override async Task<IActionResult> Login(LoginRequest request)
    {
        try
        {
            _logger.LogInformation("Login request for: {UsernameOrEmail}", request.UsernameOrEmail);

            var session = await _userService.Authenticate(request.UsernameOrEmail, request.Password);

            return Ok(ContractSession(session));
        }
        catch (TooManyLoginAttemptsException ex)
        {
            _logger.LogWarning("Login throttled for {UsernameOrEmail}", request.UsernameOrEmail);
            Response.Headers["Retry-After"] = Math.Max(1, (int)Math.Ceiling(ex.RetryAfter.TotalSeconds)).ToString();
            return StatusCode(429, ContractError("Too many failed login attempts, try again later"));
        }
        catch (InvalidOperationException ex) when (ex.Message.Contains("Invalid credentials"))
        {
            _logger.LogWarning("Authentication failed: invalid credentials");
            return Unauthorized(ContractError(ex.Message));
        }
        catch (Exception ex)
        {
            _logger.LogError(ex, "Authentication failed unexpectedly");
            return StatusCode(500, ContractError("Login failed"));
        }
    }

    public override async Task<IActionResult> Refresh(RefreshRequest request)
    {
        try
        {
            var session = await _userService.Refresh(request.RefreshToken);
            return Ok(ContractSession(session));
        }
        catch (InvalidOperationException ex) when (ex.Message.Contains("Invalid refresh token"))
        {
            _logger.LogWarning("Token refresh rejected");
            return Unauthorized(ContractError(ex.Message));
        }
        catch (Exception ex)
        {
            // Not the caller's fault and not proof the token is bad (database down, timeout):
            // answer 503 so clients keep their session and retry instead of signing the user out.
            _logger.LogError("Token refresh failed: {Message}", ex.Message);
            Response.Headers["Retry-After"] = "5";
            return StatusCode(503, ContractError("Token refresh is temporarily unavailable"));
        }
    }

    public override async Task<IActionResult> Logout(RefreshRequest request)
    {
        try
        {
            await _userService.Logout(request.RefreshToken);
        }
        catch (Exception ex)
        {
            _logger.LogError("Logout failed: {Message}", ex.Message);
            return StatusCode(500, ContractError("Logout failed"));
        }
        return NoContent();
    }

    public override async Task<IActionResult> GetProfile()
    {
        var username = AuthenticatedUsername();
        if (username == null)
            return Unauthorized(ContractError("Missing or invalid token"));

        try
        {
            _logger.LogInformation("Profile request for user: {Username}", username);
            var user = await _userService.GetProfile(username);

            return Ok(new ProfileResponse
            {
                Success = true,
                Message = "Profile retrieved successfully",
                Data = ContractUser(user)
            });
        }
        catch (InvalidOperationException ex) when (ex.Message == "User not found")
        {
            // The contract answers a failed lookup with 400.
            return BadRequest(ContractError("User not found"));
        }
        catch (Exception ex)
        {
            _logger.LogError(ex, "Profile retrieval failed unexpectedly");
            return StatusCode(500, ContractError("Profile retrieval failed"));
        }
    }

    public override async Task<IActionResult> UpdateProfile()
    {
        var username = AuthenticatedUsername();
        if (username == null)
            return Unauthorized(ContractError("Missing or invalid token"));

        ProfilePatch patch;
        try
        {
            patch = await ProfileRules.Read(Request.Body);
        }
        catch (ProfileValidationException ex)
        {
            return BadRequest(ContractError(ex.Message));
        }

        try
        {
            var user = await _userService.UpdateProfile(username, patch);
            return Ok(new ProfileResponse
            {
                Success = true,
                Message = "Profile updated",
                Data = ContractUser(user)
            });
        }
        catch (ProfileValidationException ex)
        {
            return BadRequest(ContractError(ex.Message));
        }
        catch (InvalidOperationException ex) when (ex.Message == "User not found")
        {
            return BadRequest(ContractError("User not found"));
        }
        catch (Exception ex)
        {
            _logger.LogError(ex, "Profile update failed unexpectedly");
            return StatusCode(500, ContractError("Profile update failed"));
        }
    }

    public override async Task<IActionResult> CheckUsername(string username)
    {
        _logger.LogDebug("Checking username availability: {Username}", username);
        var exists = await _userService.UsernameExists(username);

        return Ok(ContractAvailability(!exists, exists ? "Username is not available" : "Username is available"));
    }

    public override async Task<IActionResult> CheckEmail(string email)
    {
        _logger.LogDebug("Checking email availability: {Email}", email);
        var exists = await _userService.EmailExists(email);

        return Ok(ContractAvailability(!exists, exists ? "Email is not available" : "Email is available"));
    }

    private string? AuthenticatedUsername()
    {
        var authHeader = Request.Headers.Authorization.ToString();
        if (string.IsNullOrEmpty(authHeader) || !authHeader.StartsWith("Bearer "))
            return null;
        var principal = _userService.ValidateToken(authHeader["Bearer ".Length..]);
        if (principal == null)
            return null;
        return principal.FindFirst(ClaimTypes.NameIdentifier)?.Value
            ?? principal.FindFirst("sub")?.Value;
    }

    private static LoginResponse ContractSession(SessionTokens session) => new()
    {
        Token = session.AccessToken,
        Type = "Bearer",
        ExpiresIn = SecondsUntil(session.AccessTokenExpiresAt),
        RefreshToken = session.RefreshToken,
        RefreshExpiresIn = SecondsUntil(session.RefreshTokenExpiresAt),
        Id = session.User.Id,
        Username = session.User.Username,
        Email = session.User.Email,
        Roles = ContractRoles(session.User.Roles)
    };

    private static long SecondsUntil(DateTime expiresAtUtc) =>
        Math.Max(0, (long)Math.Round((expiresAtUtc - DateTime.UtcNow).TotalSeconds));

    private static User ContractUser(UserServiceDotnet.Models.User user) => new()
    {
        Id = user.Id,
        Username = user.Username,
        Email = user.Email,
        Roles = ContractRoles(user.Roles),
        LegalName = user.LegalName,
        Phone = user.Phone,
        AddressLine1 = user.AddressLine1,
        Locality = user.Locality,
        Region = user.Region,
        PostalCode = user.PostalCode,
        Country = user.Country,
        CreatedAt = ContractTime(user.CreatedAt),
        UpdatedAt = ContractTime(user.UpdatedAt ?? user.CreatedAt),
        LastLoginAt = user.LastLoginAt is { } signedInAt ? ContractTime(signedInAt) : null
    };

    private static List<string> ContractRoles(string roles) =>
        string.IsNullOrEmpty(roles) ? new List<string>() : new List<string> { roles };

    private static DateTime ContractTime(DateTime value) => value.Kind switch
    {
        DateTimeKind.Utc => value,
        DateTimeKind.Local => value.ToUniversalTime(),
        _ => DateTime.SpecifyKind(value, DateTimeKind.Utc)
    };

    private static ErrorResponse ContractError(string message) => new()
    {
        Success = false,
        Message = message
    };

    private static Availability ContractAvailability(bool available, string message) => new()
    {
        Success = true,
        Available = available,
        Message = message
    };
}
