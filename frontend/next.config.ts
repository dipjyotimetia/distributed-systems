import type { NextConfig } from 'next';
import { securityHeaders } from './src/lib/security/headers';

const nextConfig: NextConfig = {
  output: 'standalone',
  serverExternalPackages: [
    '@bufbuild/protobuf',
    '@connectrpc/connect',
    '@connectrpc/connect-node',
  ],
  images: {
    unoptimized: true,
  },
  // CSP and the other static security headers go on every response. HSTS depends on the
  // request protocol, so src/proxy.ts adds it.
  async headers() {
    return [
      {
        source: '/:path*',
        headers: securityHeaders(process.env.NODE_ENV !== 'production'),
      },
    ];
  },
};

export default nextConfig;
