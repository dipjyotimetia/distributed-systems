using UserServiceDotnet.Services;
using Xunit;

namespace UserServiceDotnet.Tests;

public class RegistrationValidatorTests
{
    [Theory]
    [InlineData("replay.user.001", "replay.user.001@example.com", "ReplayUser123!")]
    [InlineData("olivia_smith-7", "o@mail.example.org", "TestPassword123!")]
    public void AcceptsValidInput(string username, string email, string password)
    {
        Assert.Empty(RegistrationValidator.Validate(username, email, password));
    }

    [Theory]
    [InlineData("ab")]
    [InlineData("has space")]
    [InlineData("semi;colon")]
    [InlineData(".leadingdot")]
    [InlineData("<script>alert(1)</script>")]
    public void RejectsBadUsernames(string username)
    {
        Assert.NotEmpty(RegistrationValidator.ValidateUsername(username));
    }

    [Fact]
    public void RejectsUsernamesLongerThanTheColumn()
    {
        Assert.NotEmpty(RegistrationValidator.ValidateUsername(new string('a', 51)));
        Assert.Empty(RegistrationValidator.ValidateUsername(new string('a', 50)));
    }

    [Theory]
    [InlineData("")]
    [InlineData("plain")]
    [InlineData("a@b")]
    [InlineData("a b@example.com")]
    [InlineData("@example.com")]
    [InlineData("user@example..com")]
    public void RejectsBadEmails(string email)
    {
        Assert.NotEmpty(RegistrationValidator.ValidateEmail(email));
    }

    [Fact]
    public void RejectsEmailsLongerThanTheColumn()
    {
        var email = new string('a', 90) + "@example.com";
        Assert.NotEmpty(RegistrationValidator.ValidateEmail(email));
    }

    [Theory]
    [InlineData("Sh0rt")]
    [InlineData("alllowercase123")]
    [InlineData("ALLUPPERCASE123")]
    [InlineData("NoDigitsHereAtAll")]
    public void RejectsWeakPasswords(string password)
    {
        Assert.NotEmpty(RegistrationValidator.ValidatePassword(password));
    }

    [Fact]
    public void RejectsPasswordsBcryptWouldTruncate()
    {
        var tooLong = "Aa1" + new string('x', 70);
        Assert.NotEmpty(RegistrationValidator.ValidatePassword(tooLong));
        Assert.Empty(RegistrationValidator.ValidatePassword("Aa1" + new string('x', 69)));
    }

    [Fact]
    public void ReportsEveryProblemAtOnce()
    {
        var problems = RegistrationValidator.Validate("", "nope", "weak");
        Assert.True(problems.Count >= 3);
    }
}
