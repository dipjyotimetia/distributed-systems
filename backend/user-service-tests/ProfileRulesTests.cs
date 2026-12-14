using System.Text;
using System.Text.Json;
using UserServiceDotnet.Models;
using UserServiceDotnet.Services;
using Xunit;

namespace UserServiceDotnet.Tests;

public class ProfileRulesTests
{
    [Fact]
    public async Task StoresASydneyContactAndLeavesOmittedFieldsAlone()
    {
        var user = new User { Username = "ada", Email = "ada@example.com", LegalName = "Keep" };
        var patch = await ProfileRules.Read(Json("""{"phone":" +61400111222 ","country":"au","postalCode":"2000","locality":"Sydney"}"""));

        ProfileRules.Apply(user, patch);

        Assert.Equal("Keep", user.LegalName);
        Assert.Equal("+61400111222", user.Phone);
        Assert.Equal("AU", user.Country);
        Assert.Equal("2000", user.PostalCode);
        Assert.Equal("Sydney", user.Locality);
    }

    [Fact]
    public async Task RejectsABadPhoneAnIncompleteAddressAndAnUnknownCountry()
    {
        var user = new User();
        await Assert.ThrowsAsync<ProfileValidationException>(() => Apply(user, """{"phone":"0400111222"}"""));
        await Assert.ThrowsAsync<ProfileValidationException>(() => Apply(user, """{"addressLine1":"1 George St"}"""));
        await Assert.ThrowsAsync<ProfileValidationException>(() => Apply(user, """{"country":"XX"}"""));
        await Assert.ThrowsAsync<ProfileValidationException>(() => Apply(user, """{"country":"AU","postalCode":"200"}"""));
    }

    [Fact]
    public async Task NullClearsAField()
    {
        var user = new User { Phone = "+61400111222", Country = "AU", PostalCode = "2000" };
        ProfileRules.Apply(user, await ProfileRules.Read(Json("""{"phone":null,"postalCode":"  "}""")));
        Assert.Null(user.Phone);
        Assert.Null(user.PostalCode);
        Assert.Equal("AU", user.Country);
    }

    [Fact]
    public async Task ChangingCountryChecksTheNewPostcodeAgainstTheNewCountry()
    {
        var user = new User { Country = "AU", PostalCode = "2000", Locality = "Sydney" };

        ProfileRules.Apply(user, await ProfileRules.Read(Json("""{"country":"GB","postalCode":"SW1A 1AA","locality":"London"}""")));

        Assert.Equal("GB", user.Country);
        Assert.Equal("SW1A 1AA", user.PostalCode);
        Assert.Equal("London", user.Locality);
    }

    [Theory]
    [InlineData("সুনীল গঙ্গোপাধ্যায়")]
    [InlineData("अनुराधा शर्मा")]
    [InlineData("Jose\u0301 Mun\u0303oz")]
    public async Task AcceptsNamesWithCombiningMarks(string name)
    {
        var user = new User();
        var json = JsonSerializer.Serialize(new { legalName = name });

        ProfileRules.Apply(user, await ProfileRules.Read(Json(json)));

        Assert.Equal(name, user.LegalName);
    }

    private static Task Apply(User user, string json) =>
        ApplyAsync(user, json);

    private static async Task ApplyAsync(User user, string json) =>
        ProfileRules.Apply(user, await ProfileRules.Read(Json(json)));

    private static Stream Json(string json) => new MemoryStream(Encoding.UTF8.GetBytes(json));
}
