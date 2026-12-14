using System.Globalization;
using System.Text.Json;
using System.Text.RegularExpressions;
using UserServiceDotnet.Models;

namespace UserServiceDotnet.Services;

/// <summary>A JSON field that was present on the request, including an explicit null.</summary>
public readonly record struct OptionalString(bool Present, string? Value)
{
    public static OptionalString Absent { get; } = new(false, null);
}

/// <summary>Contact fields on a profile update. Absent fields are left unchanged; null or blank clears.</summary>
public sealed class ProfilePatch
{
    public OptionalString LegalName { get; init; }
    public OptionalString Phone { get; init; }
    public OptionalString AddressLine1 { get; init; }
    public OptionalString Locality { get; init; }
    public OptionalString Region { get; init; }
    public OptionalString PostalCode { get; init; }
    public OptionalString Country { get; init; }
}

public sealed class ProfileValidationException : Exception
{
    public ProfileValidationException(string message) : base(message) { }
}

/// <summary>Contact-detail rules for the customer profile. Username, email and password are not changed here.</summary>
public static class ProfileRules
{
    // Combining marks (\p{M}) follow a letter in Indic scripts (vowel signs, virama) and in decomposed accents.
    private static readonly Regex LegalName = new(@"^[\p{L}][\p{L}\p{M} .'-]{0,79}$", RegexOptions.CultureInvariant);
    private static readonly Regex Phone = new(@"^\+[1-9]\d{7,14}$", RegexOptions.CultureInvariant);
    private static readonly Regex Postal = new(@"^[A-Z0-9][A-Z0-9 -]{1,8}[A-Z0-9]$", RegexOptions.CultureInvariant);

    public static async Task<ProfilePatch> Read(Stream body)
    {
        JsonDocument document;
        try
        {
            document = await JsonDocument.ParseAsync(body);
        }
        catch (JsonException)
        {
            throw new ProfileValidationException("Invalid profile");
        }

        using (document)
        {
            if (document.RootElement.ValueKind != JsonValueKind.Object)
                throw new ProfileValidationException("Invalid profile");

            var root = document.RootElement;
            return new ProfilePatch
            {
                LegalName = Field(root, "legalName"),
                Phone = Field(root, "phone"),
                AddressLine1 = Field(root, "addressLine1"),
                Locality = Field(root, "locality"),
                Region = Field(root, "region"),
                PostalCode = Field(root, "postalCode"),
                Country = Field(root, "country")
            };
        }
    }

    public static void Apply(User user, ProfilePatch patch)
    {
        if (patch.LegalName.Present)
            user.LegalName = Name(patch.LegalName.Value);
        if (patch.Phone.Present)
            user.Phone = PhoneNumber(patch.Phone.Value);
        if (patch.AddressLine1.Present)
            user.AddressLine1 = Line(patch.AddressLine1.Value, "addressLine1", 100);
        if (patch.Locality.Present)
            user.Locality = Line(patch.Locality.Value, "locality", 80);
        if (patch.Region.Present)
            user.Region = Line(patch.Region.Value, "region", 40);
        // Resolve the new country first, so a postcode sent with it is checked against that country.
        if (patch.Country.Present)
            user.Country = CountryCode(patch.Country.Value);
        if (patch.PostalCode.Present)
            user.PostalCode = Postcode(patch.PostalCode.Value, user.Country);
        RequireCompleteAddress(user);
    }

    private static OptionalString Field(JsonElement root, string name)
    {
        if (!root.TryGetProperty(name, out var value))
            return OptionalString.Absent;
        return value.ValueKind switch
        {
            JsonValueKind.Null => new OptionalString(true, null),
            JsonValueKind.String => new OptionalString(true, value.GetString()),
            _ => throw new ProfileValidationException($"{name} must be a string")
        };
    }

    private static string? Name(string? value)
    {
        var text = BlankToNull(value);
        if (text == null)
            return null;
        if (!LegalName.IsMatch(text))
            throw new ProfileValidationException("legalName must be 1-80 letters");
        return text;
    }

    private static string? PhoneNumber(string? value)
    {
        var text = BlankToNull(value);
        if (text == null)
            return null;
        if (!Phone.IsMatch(text))
            throw new ProfileValidationException("phone must be an E.164 number");
        return text;
    }

    private static string? Line(string? value, string field, int max)
    {
        var text = BlankToNull(value);
        if (text == null)
            return null;
        if (text.Length > max || text.Any(char.IsControl))
            throw new ProfileValidationException($"{field} is invalid");
        return text;
    }

    private static string? CountryCode(string? value)
    {
        var text = BlankToNull(value)?.ToUpperInvariant();
        if (text == null)
            return null;
        try
        {
            _ = new RegionInfo(text);
        }
        catch (ArgumentException)
        {
            throw new ProfileValidationException("country must be an ISO 3166-1 alpha-2 code");
        }
        return text;
    }

    private static string? Postcode(string? value, string? country)
    {
        var text = BlankToNull(value)?.ToUpperInvariant();
        if (text == null)
            return null;
        if (country == "AU")
        {
            if (text.Length != 4 || text.Any(ch => !char.IsDigit(ch)))
                throw new ProfileValidationException("postalCode must be four digits for AU");
            return text;
        }
        if (!Postal.IsMatch(text))
            throw new ProfileValidationException("postalCode is invalid");
        return text;
    }

    private static void RequireCompleteAddress(User user)
    {
        var started = user.AddressLine1 != null || user.Locality != null || user.Region != null || user.PostalCode != null;
        if (started && user.Country == null)
            throw new ProfileValidationException("country is required when an address is stored");
        if (user.Country == "AU" && user.PostalCode != null && (user.PostalCode.Length != 4 || user.PostalCode.Any(ch => !char.IsDigit(ch))))
            throw new ProfileValidationException("postalCode must be four digits for AU");
    }

    private static string? BlankToNull(string? value)
    {
        if (string.IsNullOrWhiteSpace(value))
            return null;
        return value.Trim();
    }
}
