import { isIP } from 'node:net';

/**
 * The gateway rate-limits public routes per client IP, which it reads from the last
 * X-Forwarded-For entry. A client can send any X-Forwarded-For it likes, so the incoming
 * header is never passed on as it is: Next.js works out the client address itself and sends
 * the gateway a single entry.
 *
 * TRUSTED_INGRESS_HOPS says how many proxies in front of Next.js append to X-Forwarded-For
 * (a load balancer or ingress controller). The client is the entry that many places from the
 * right, which the nearest trusted proxy wrote, not the client. With the default of 0 the
 * header is ignored entirely and the gateway sees this server's own address, so every caller
 * shares one bucket: safe, but coarse. Do not set it above the real number of proxies, and do
 * not expose Next.js directly to the internet with a value above 0.
 */
export function clientForwardingHeaders(request: Request): Record<string, string> {
  const ip = clientIp(request.headers.get('x-forwarded-for'), trustedIngressHops());
  return ip ? { 'x-forwarded-for': ip } : {};
}

export function trustedIngressHops(env: NodeJS.ProcessEnv = process.env): number {
  const hops = Number.parseInt(env.TRUSTED_INGRESS_HOPS ?? '0', 10);
  return Number.isInteger(hops) && hops > 0 ? hops : 0;
}

export function clientIp(forwardedFor: string | null, hops: number): string | null {
  if (!forwardedFor || hops <= 0) return null;
  const entries = forwardedFor.split(',').map((entry) => entry.trim());
  const entry = entries[entries.length - hops];
  return entry && isIP(entry) ? entry : null;
}
