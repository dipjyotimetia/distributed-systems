// Four-eyes proposal details are operator-only. kyc-service never sets them on
// customer RPCs, but the BFF emits zero values, so drop them to keep the
// customer response shape unchanged.
const operatorOnly = [
  'pendingApproval',
  'proposedBy',
  'proposedDecision',
  'proposedAt',
];

function customerCase(item: unknown) {
  if (!item || typeof item !== 'object') return item;
  const copy = { ...(item as Record<string, unknown>) };
  for (const key of operatorOnly) delete copy[key];
  return copy;
}

export function customerView(body: Record<string, unknown>) {
  const view = customerCase(body) as Record<string, unknown>;
  if ('latest' in view) view.latest = customerCase(view.latest);
  return view;
}
