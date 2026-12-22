using Microsoft.AspNetCore.Mvc;
using Microsoft.EntityFrameworkCore;
using UserServiceDotnet.Data;
using UserServiceDotnet.Services;

namespace UserServiceDotnet.Controllers;

/// <summary>
/// Service-to-service only: the gateway has no route to <c>/internal</c>, and customer tokens are not accepted.
/// </summary>
[ApiController]
public class CustomerLookupController : ControllerBase
{
    private readonly AppDbContext _db;
    private readonly CustomerLookupTokens _tokens;

    public CustomerLookupController(AppDbContext db, CustomerLookupTokens tokens)
    {
        _db = db;
        _tokens = tokens;
    }

    /// <summary>The customer's legal name; 404 when there is no such customer or they have not given one.</summary>
    [HttpGet("/internal/v1/customers/{id:long}/name")]
    public async Task<IActionResult> Name(long id)
    {
        if (!_tokens.Allows(Request.Headers.Authorization, id))
            return Unauthorized();
        var name = await _db.Users.AsNoTracking().Where(user => user.Id == id).Select(user => user.LegalName)
            .FirstOrDefaultAsync();
        return string.IsNullOrWhiteSpace(name) ? NotFound() : Ok(new { legalName = name });
    }
}
