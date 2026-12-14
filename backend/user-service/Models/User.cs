using System.ComponentModel.DataAnnotations;
using System.ComponentModel.DataAnnotations.Schema;

namespace UserServiceDotnet.Models;

[Table("users", Schema = "user_service")]
public class User
{
    [Key]
    [DatabaseGenerated(DatabaseGeneratedOption.Identity)]
    [Column("id")]
    public long Id { get; set; }

    [Required]
    [MaxLength(50)]
    [Column("username")]
    public string Username { get; set; } = string.Empty;

    [Required]
    [MaxLength(100)]
    [Column("email")]
    public string Email { get; set; } = string.Empty;

    [Required]
    [MaxLength(255)]
    [Column("password_hash")]
    public string PasswordHash { get; set; } = string.Empty;

    [Required]
    [MaxLength(50)]
    [Column("roles")]
    public string Roles { get; set; } = "USER";

    [Column("created_at")]
    public DateTime CreatedAt { get; set; }

    [Column("updated_at")]
    public DateTime? UpdatedAt { get; set; }

    /// <summary>UTC time of the last successful password login. Null until the first one.</summary>
    [Column("last_login_at")]
    public DateTime? LastLoginAt { get; set; }

    [MaxLength(80)]
    [Column("legal_name")]
    public string? LegalName { get; set; }

    [MaxLength(16)]
    [Column("phone")]
    public string? Phone { get; set; }

    [MaxLength(100)]
    [Column("address_line1")]
    public string? AddressLine1 { get; set; }

    [MaxLength(80)]
    [Column("locality")]
    public string? Locality { get; set; }

    [MaxLength(40)]
    [Column("region")]
    public string? Region { get; set; }

    [MaxLength(10)]
    [Column("postal_code")]
    public string? PostalCode { get; set; }

    [MaxLength(2)]
    [Column("country")]
    public string? Country { get; set; }
}
