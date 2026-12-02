/**
 * The gateway rate-limits public routes per client IP, which it reads from the last
 * X-Forwarded-For entry. Server-side proxies call the gateway themselves, so they pass the
 * header set by the ingress/load balancer in front of Next.js along. Without one the
 * gateway sees this server's own address.
 */
export function clientForwardingHeaders(request: Request): Record<string, string> {
  const forwarded = request.headers.get('x-forwarded-for');
  return forwarded ? { 'x-forwarded-for': forwarded } : {};
}
