using System.ComponentModel.DataAnnotations;
using System.ComponentModel.DataAnnotations.Schema;

namespace UserServiceDotnet.Models;

/// <summary>
/// One opaque refresh token. Only the SHA-256 of the token is stored. Every token
/// belongs to a family (one per login); rotating a token marks it used and issues a
/// successor in the same family, and presenting a used token again revokes the family.
/// </summary>
[Table("refresh_tokens", Schema = "user_service")]
public class RefreshToken
{
    [Key]
    [DatabaseGenerated(DatabaseGeneratedOption.Identity)]
    [Column("id")]
    public long Id { get; set; }

    [Column("user_id")]
    public long UserId { get; set; }

    [Column("family_id")]
    public Guid FamilyId { get; set; }

    /// <summary>Login time of the family. The family stops renewing MaxSessionAge after this.</summary>
    [Column("family_created_at")]
    public DateTime FamilyCreatedAt { get; set; }

    [Required]
    [MaxLength(64)]
    [Column("token_hash")]
    public string TokenHash { get; set; } = string.Empty;

    [Column("created_at")]
    public DateTime CreatedAt { get; set; }

    [Column("expires_at")]
    public DateTime ExpiresAt { get; set; }

    /// <summary>Set when the token was exchanged for a successor.</summary>
    [Column("used_at")]
    public DateTime? UsedAt { get; set; }

    /// <summary>Id of the successor issued when this token was first exchanged.</summary>
    [Column("replaced_by_id")]
    public long? ReplacedById { get; set; }

    /// <summary>Set on logout or when reuse of a rotated token revoked the family.</summary>
    [Column("revoked_at")]
    public DateTime? RevokedAt { get; set; }
}
