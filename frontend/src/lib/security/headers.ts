// Security response headers for the Next.js app. Kept free of Next imports so next.config.ts
// can load it and Jest can test it.

/**
 * Content-Security-Policy for pages and API responses.
 *
 * The browser only talks to this origin (relative URLs, including the /api/otel trace
 * relay), so connect-src is 'self'. Next.js emits inline bootstrap scripts, so script-src
 * needs 'unsafe-inline' until the app moves to per-request nonces; development also needs
 * 'unsafe-eval' for React's debugging tools. Framing, plugins and foreign form posts are
 * refused outright.
 */
export function contentSecurityPolicy(isDevelopment = false): string {
  const script = ["'self'", "'unsafe-inline'"];
  if (isDevelopment) script.push("'unsafe-eval'");
  return [
    "default-src 'self'",
    `script-src ${script.join(' ')}`,
    "style-src 'self' 'unsafe-inline'",
    "img-src 'self' data: blob:",
    "font-src 'self' data:",
    "connect-src 'self'",
    "object-src 'none'",
    "base-uri 'self'",
    "form-action 'self'",
    "frame-ancestors 'none'",
  ].join('; ');
}

export function securityHeaders(
  isDevelopment = false,
): { key: string; value: string }[] {
  return [
    { key: 'Content-Security-Policy', value: contentSecurityPolicy(isDevelopment) },
    { key: 'X-Content-Type-Options', value: 'nosniff' },
    { key: 'X-Frame-Options', value: 'DENY' },
    { key: 'Referrer-Policy', value: 'strict-origin-when-cross-origin' },
    {
      key: 'Permissions-Policy',
      value: 'camera=(), microphone=(), geolocation=(), payment=()',
    },
  ];
}

export const HSTS_VALUE = 'max-age=31536000; includeSubDomains';

/** HSTS only makes sense (and is only honoured) over HTTPS, directly or via a TLS-terminating proxy. */
export function isHttps(request: {
  nextUrl: { protocol: string };
  headers: { get(name: string): string | null };
}): boolean {
  if (request.nextUrl.protocol === 'https:') return true;
  const forwarded = request.headers.get('x-forwarded-proto');
  return forwarded?.split(',')[0].trim().toLowerCase() === 'https';
}
