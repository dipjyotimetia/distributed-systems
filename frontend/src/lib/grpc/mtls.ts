import tls from 'tls';

export const PQ_GROUP = 'X25519MLKEM768';
const CLASSICAL_GROUPS = 'X25519:P-256';

let cachedSupport: boolean | undefined;

/** True when the runtime OpenSSL knows the hybrid X25519MLKEM768 group. */
export function detectHybridPqSupport(): boolean {
  if (cachedSupport === undefined) {
    try {
      tls.createSecureContext({ ecdhCurve: PQ_GROUP });
      cachedSupport = true;
    } catch {
      cachedSupport = false;
    }
  }
  return cachedSupport;
}

export interface MtlsMaterial {
  ca: Buffer | string;
  key: Buffer | string;
  cert: Buffer | string;
  servername: string;
}

export type MtlsEnv = Record<string, string | undefined>;
/**
 * Builds Node TLS client options for internal mTLS gRPC: TLS 1.3 only, with
 * hybrid post-quantum key exchange preferred when OpenSSL supports it.
 * `pqSupported` is injectable for tests.
 */
export function buildMtlsOptions(
  material: MtlsMaterial,
  env: MtlsEnv = process.env,
  pqSupported: () => boolean = detectHybridPqSupport,
) {
  const required = env.MTLS_PQ_REQUIRED === 'true';
  const supported = pqSupported();
  if (required && !supported) {
    throw new Error(
      `MTLS_PQ_REQUIRED=true but this Node/OpenSSL runtime does not support ${PQ_GROUP}; use Node 24+ with OpenSSL 3.5+`,
    );
  }
  const ecdhCurve = required
    ? PQ_GROUP
    : supported
      ? `${PQ_GROUP}:${CLASSICAL_GROUPS}`
      : CLASSICAL_GROUPS;
  return {
    ...material,
    minVersion: 'TLSv1.3' as const,
    ecdhCurve,
  };
}
