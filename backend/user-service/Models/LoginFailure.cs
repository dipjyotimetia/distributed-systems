using System.ComponentModel.DataAnnotations;
using System.ComponentModel.DataAnnotations.Schema;

namespace UserServiceDotnet.Models;

/// <summary>One failed login for a submitted username or email (lower-cased), whether or not it exists.</summary>
[Table("login_failures", Schema = "user_service")]
public class LoginFailure
{
    [Key]
    [DatabaseGenerated(DatabaseGeneratedOption.Identity)]
    [Column("id")]
    public long Id { get; set; }

    [Required]
    [MaxLength(100)]
    [Column("login_key")]
    public string LoginKey { get; set; } = string.Empty;

    [Column("attempted_at")]
    public DateTime AttemptedAt { get; set; }
}
