/**
 * @jest-environment node
 */
import { execFileSync } from 'child_process';
import fs from 'fs';
import os from 'os';
import path from 'path';
import tls from 'tls';
import { PQ_GROUP, buildMtlsOptions, detectHybridPqSupport } from '../mtls';

const material = { ca: 'ca', key: 'key', cert: 'cert', servername: 'svc' };

describe('buildMtlsOptions', () => {
  it('requires TLS 1.3 and passes material through', () => {
    const o = buildMtlsOptions(material, {}, () => false);
    expect(o.minVersion).toBe('TLSv1.3');
    expect(o).toMatchObject(material);
  });

  it('prefers the hybrid group when supported', () => {
    expect(buildMtlsOptions(material, {}, () => true).ecdhCurve).toBe(
      'X25519MLKEM768:X25519:P-256',
    );
  });

  it('omits the hybrid group when unsupported', () => {
    expect(buildMtlsOptions(material, {}, () => false).ecdhCurve).toBe(
      'X25519:P-256',
    );
  });

  it('uses only the hybrid group when MTLS_PQ_REQUIRED=true', () => {
    expect(
      buildMtlsOptions(material, { MTLS_PQ_REQUIRED: 'true' }, () => true)
        .ecdhCurve,
    ).toBe('X25519MLKEM768');
  });

  it('fails fast when MTLS_PQ_REQUIRED=true and unsupported', () => {
    expect(() =>
      buildMtlsOptions(material, { MTLS_PQ_REQUIRED: 'true' }, () => false),
    ).toThrow(/MTLS_PQ_REQUIRED=true.*X25519MLKEM768/);
  });
});

describe('TLS handshake', () => {
  let dir: string;
  let key: string;
  let cert: string;

  beforeAll(() => {
    // Throwaway self-signed cert generated at test time; nothing committed.
    dir = fs.mkdtempSync(path.join(os.tmpdir(), 'mtls-test-'));
    const keyPath = path.join(dir, 'key.pem');
    const certPath = path.join(dir, 'cert.pem');
    execFileSync(
      'openssl',
      [
        'req',
        '-x509',
        '-newkey',
        'ec',
        '-pkeyopt',
        'ec_paramgen_curve:P-256',
        '-nodes',
        '-keyout',
        keyPath,
        '-out',
        certPath,
        '-days',
        '1',
        '-subj',
        '/CN=localhost',
        '-addext',
        'subjectAltName=DNS:localhost',
      ],
      { stdio: 'ignore' },
    );
    key = fs.readFileSync(keyPath, 'utf8');
    cert = fs.readFileSync(certPath, 'utf8');
  });

  afterAll(() => fs.rmSync(dir, { recursive: true, force: true }));

  function handshake(serverCurve: string, env: Record<string, string> = {}) {
    const server = tls.createServer({
      key,
      cert,
      minVersion: 'TLSv1.3',
      ecdhCurve: serverCurve,
    });
    return new Promise<{ version: string | null; group?: string }>(
      (resolve, reject) => {
        server.on('secureConnection', s => s.end());
        server.on('tlsClientError', () => undefined);
        server.listen(0, '127.0.0.1', () => {
          const { port } = server.address() as { port: number };
          const opts = buildMtlsOptions(
            { ca: cert, key, cert, servername: 'localhost' },
            env,
          );
          const client = tls.connect({ ...opts, host: '127.0.0.1', port });
          client.on('error', e => {
            server.close();
            reject(e);
          });
          client.on('secureConnect', () => {
            // Node reports an empty object for hybrid groups, so the name is
            // only informational; success against a PQ-only client is proof.
            const info = client.getEphemeralKeyInfo() as { name?: string };
            const version = client.getProtocol();
            client.end();
            server.close();
            resolve({ version, group: info.name });
          });
        });
      },
    );
  }

  it('negotiates TLS 1.3 with a classical server', async () => {
    expect((await handshake('X25519')).version).toBe('TLSv1.3');
  });

  const pqIt = detectHybridPqSupport() ? it : it.skip;

  pqIt('negotiates X25519MLKEM768 when the client requires it', async () => {
    const r = await handshake(`${PQ_GROUP}:X25519`, {
      MTLS_PQ_REQUIRED: 'true',
    });
    expect(r.version).toBe('TLSv1.3');
    if (r.group) expect(r.group).toBe(PQ_GROUP);
  });

  pqIt('PQ-required client refuses a classical-only server', async () => {
    await expect(
      handshake('X25519', { MTLS_PQ_REQUIRED: 'true' }),
    ).rejects.toThrow();
  });
});
