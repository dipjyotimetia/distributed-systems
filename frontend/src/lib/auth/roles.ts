/**
 * Roles come from the `roles` claim user-service issues (`USER` or `ADMIN`). Held transfers,
 * incidents and payments operations authorize on `ADMIN`, so their pages gate on it. Disputes
 * and KYC operations authorize by user ID (DISPUTES_OPERATOR_IDS / KYC_OPERATOR_IDS) instead,
 * so their pages are not role-gated. The UI only hides what the caller cannot use: every
 * operations API still enforces its own rule.
 */
export const OPERATIONS_ROLES = ['ADMIN'] as const;

function normalize(role: string): string {
  return role.trim().toUpperCase().replace(/^ROLE_/, '');
}

export function hasAnyRole(
  user: { roles?: readonly string[] | null } | null | undefined,
  allowed: readonly string[],
): boolean {
  if (!user?.roles?.length) return false;
  const wanted = new Set(allowed.map(normalize));
  return user.roles.some((role) => wanted.has(normalize(role)));
}

export function canUseOperations(user: { roles?: readonly string[] | null } | null | undefined) {
  return hasAnyRole(user, OPERATIONS_ROLES);
}
