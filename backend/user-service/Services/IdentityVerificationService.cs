using System.Text;
using System.Text.Json;

namespace UserServiceDotnet.Services;

/// <summary>
/// Optional post-registration identity checks (Socure email risk, Jumio initiation, HIBP breach
/// lookup). Each provider runs only when its base URL is configured explicitly
/// (SOCURE_BASE_URL, JUMIO_BASE_URL, HIBP_BASE_URL); with none set, the service does nothing.
/// There are no built-in provider hosts or placeholder keys: the provider-isolation overlay and the
/// replay gate point the URLs at fixtures, and a real deployment supplies its own URLs and keys
/// (SOCURE_API_KEY, JUMIO_API_TOKEN, HIBP_API_KEY). The checks are advisory: they run after the
/// response, outcomes are logged (status codes only), and failures never affect registration.
/// Emails are never logged in full.
/// </summary>
public class IdentityVerificationService
{
    private static readonly TimeSpan CallTimeout = TimeSpan.FromSeconds(5);

    private readonly HttpClient _httpClient;
    private readonly ILogger<IdentityVerificationService> _logger;
    private readonly string? _socureApiKey;
    private readonly string? _jumioApiToken;
    private readonly string? _hibpApiKey;
    private readonly string? _socureBaseUrl;
    private readonly string? _jumioBaseUrl;
    private readonly string? _hibpBaseUrl;

    public IdentityVerificationService(
        HttpClient httpClient,
        ILogger<IdentityVerificationService> logger,
        IConfiguration configuration)
    {
        _httpClient = httpClient;
        _logger = logger;
        _socureApiKey = NullIfBlank(configuration["SOCURE_API_KEY"]);
        _jumioApiToken = NullIfBlank(configuration["JUMIO_API_TOKEN"]);
        _hibpApiKey = NullIfBlank(configuration["HIBP_API_KEY"]);
        _socureBaseUrl = NullIfBlank(configuration["SOCURE_BASE_URL"])?.TrimEnd('/');
        _jumioBaseUrl = NullIfBlank(configuration["JUMIO_BASE_URL"])?.TrimEnd('/');
        _hibpBaseUrl = NullIfBlank(configuration["HIBP_BASE_URL"])?.TrimEnd('/');
    }

    /// <summary>True when at least one provider has an explicit base URL.</summary>
    public bool Enabled => _socureBaseUrl != null || _jumioBaseUrl != null || _hibpBaseUrl != null;

    /// <summary>
    /// Starts the configured checks in the background and returns the task that runs them. The task
    /// never faults: every failure is caught and logged. Callers need not await it.
    /// </summary>
    public Task VerifyIdentityAsync(string email, long userId)
    {
        if (!Enabled)
            return Task.CompletedTask;

        _logger.LogInformation("Starting identity verification for user {UserId} ({Email})", userId, MaskEmail(email));
        return Task.Run(() => RunChecksAsync(email, userId));
    }

    private async Task RunChecksAsync(string email, long userId)
    {
        try
        {
            var checks = new List<Task>();
            if (_socureBaseUrl != null)
                checks.Add(CallAsync("Socure", userId, () => SocureRequest(email)));
            if (_jumioBaseUrl != null)
                checks.Add(CallAsync("Jumio", userId, () => JumioRequest(email, userId)));
            if (_hibpBaseUrl != null)
                checks.Add(CallAsync("HIBP", userId, () => HibpRequest(email)));
            await Task.WhenAll(checks);
            _logger.LogInformation("Identity verification complete for user {UserId}", userId);
        }
        catch (Exception ex)
        {
            _logger.LogError(ex, "Identity verification failed unexpectedly for user {UserId}", userId);
        }
    }

    private async Task CallAsync(string provider, long userId, Func<HttpRequestMessage> build)
    {
        try
        {
            using var request = build();
            using var cts = new CancellationTokenSource(CallTimeout);
            using var response = await _httpClient.SendAsync(request, cts.Token);
            if (response.IsSuccessStatusCode)
                _logger.LogInformation("{Provider} check for user {UserId} returned {Status}", provider, userId, (int)response.StatusCode);
            else
                _logger.LogWarning("{Provider} check for user {UserId} returned {Status}", provider, userId, (int)response.StatusCode);
        }
        catch (Exception ex)
        {
            _logger.LogWarning("{Provider} check for user {UserId} failed: {Error}", provider, userId, ex.GetType().Name);
        }
    }

    private HttpRequestMessage SocureRequest(string email)
    {
        var request = new HttpRequestMessage(HttpMethod.Post, $"{_socureBaseUrl}/api/3.0/EmailAuthScore");
        if (_socureApiKey != null)
            request.Headers.TryAddWithoutValidation("Authorization", $"SocureApiKey {_socureApiKey}");
        request.Content = new StringContent(
            JsonSerializer.Serialize(new { modules = new[] { "emailrisk" }, email }),
            Encoding.UTF8, "application/json");
        return request;
    }

    private HttpRequestMessage JumioRequest(string email, long userId)
    {
        var request = new HttpRequestMessage(HttpMethod.Post, $"{_jumioBaseUrl}/api/v4/initiate");
        if (_jumioApiToken != null)
            request.Headers.TryAddWithoutValidation("Authorization", $"Bearer {_jumioApiToken}");
        request.Content = new StringContent(
            JsonSerializer.Serialize(new { customerInternalReference = $"apex-user-{userId}", userReference = email }),
            Encoding.UTF8, "application/json");
        return request;
    }

    private HttpRequestMessage HibpRequest(string email)
    {
        var request = new HttpRequestMessage(HttpMethod.Get,
            $"{_hibpBaseUrl}/api/v3/breachedaccount/{Uri.EscapeDataString(email)}");
        if (_hibpApiKey != null)
            request.Headers.TryAddWithoutValidation("hibp-api-key", _hibpApiKey);
        request.Headers.TryAddWithoutValidation("user-agent", "ApexBanking/1.0");
        return request;
    }

    /// <summary>"alice@example.com" becomes "a***@example.com"; anything without an @ becomes "***".</summary>
    public static string MaskEmail(string? email)
    {
        if (string.IsNullOrEmpty(email))
            return "***";
        var at = email.LastIndexOf('@');
        if (at <= 0)
            return "***";
        return email[0] + "***" + email[at..];
    }

    private static string? NullIfBlank(string? value) => string.IsNullOrWhiteSpace(value) ? null : value.Trim();
}
