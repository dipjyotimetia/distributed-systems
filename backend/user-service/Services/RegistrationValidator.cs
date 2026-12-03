using System.Text;
using System.Text.RegularExpressions;

namespace UserServiceDotnet.Services;

/// <summary>
/// Input rules for registration. Kept free of framework types so they can be unit tested.
/// Limits mirror the users table: username 50, email 100; bcrypt only uses the first 72 bytes
/// of a password, so longer passwords are rejected instead of being silently truncated.
/// </summary>
public static class RegistrationValidator
{
    public const int UsernameMinLength = 3;
    public const int UsernameMaxLength = 50;
    public const int EmailMaxLength = 100;
    public const int PasswordMinLength = 8;
    public const int PasswordMaxBytes = 72;

    private static readonly Regex UsernamePattern =
        new("^[A-Za-z0-9][A-Za-z0-9._-]*$", RegexOptions.Compiled | RegexOptions.CultureInvariant);

    private static readonly Regex EmailPattern =
        new(@"^[^@\s]+@[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?(?:\.[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?)+$",
            RegexOptions.Compiled | RegexOptions.CultureInvariant);

    public static IReadOnlyList<string> Validate(string? username, string? email, string? password)
    {
        var errors = new List<string>();
        errors.AddRange(ValidateUsername(username));
        errors.AddRange(ValidateEmail(email));
        errors.AddRange(ValidatePassword(password));
        return errors;
    }

    public static IEnumerable<string> ValidateUsername(string? username)
    {
        if (string.IsNullOrEmpty(username))
        {
            yield return "Username is required";
            yield break;
        }
        if (username.Length < UsernameMinLength || username.Length > UsernameMaxLength)
            yield return $"Username must be {UsernameMinLength}-{UsernameMaxLength} characters";
        if (!UsernamePattern.IsMatch(username))
            yield return "Username may contain only letters, digits, '.', '_' and '-' and must start with a letter or digit";
    }

    public static IEnumerable<string> ValidateEmail(string? email)
    {
        if (string.IsNullOrEmpty(email))
        {
            yield return "Email is required";
            yield break;
        }
        if (email.Length > EmailMaxLength)
            yield return $"Email must be at most {EmailMaxLength} characters";
        else if (!EmailPattern.IsMatch(email))
            yield return "Email address is not valid";
    }

    public static IEnumerable<string> ValidatePassword(string? password)
    {
        if (string.IsNullOrEmpty(password))
        {
            yield return "Password is required";
            yield break;
        }
        if (password.Length < PasswordMinLength)
            yield return $"Password must be at least {PasswordMinLength} characters";
        if (Encoding.UTF8.GetByteCount(password) > PasswordMaxBytes)
            yield return $"Password must be at most {PasswordMaxBytes} bytes";
        if (!password.Any(char.IsLower) || !password.Any(char.IsUpper) || !password.Any(char.IsDigit))
            yield return "Password must contain a lowercase letter, an uppercase letter and a digit";
    }
}
