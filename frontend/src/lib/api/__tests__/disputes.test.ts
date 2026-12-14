/** @jest-environment node */

import {
  ResolutionDecisionError,
  decideResolution,
  decisionErrorMessage,
  formatMinor,
  withdrawDispute,
} from '../disputes';

let fetchMock: jest.Mock;

beforeEach(() => {
  fetchMock = jest.fn();
  globalThis.fetch = fetchMock as unknown as typeof fetch;
});

describe('withdrawDispute', () => {
  it('posts to the customer withdraw route with no body', async () => {
    fetchMock.mockResolvedValue(Response.json({ id: 7, status: 'WITHDRAWN' }));
    expect(await withdrawDispute(7)).toEqual({ id: 7, status: 'WITHDRAWN' });
    const [url, init] = fetchMock.mock.calls[0];
    expect(url).toBe('/api/v1/disputes/7/withdraw');
    expect(init.method).toBe('POST');
    expect(init.body).toBeUndefined();
    expect(init.headers['Content-Type']).toBe('application/json');
  });

  it('surfaces the server message', async () => {
    fetchMock.mockResolvedValue(
      Response.json(
        { message: 'Dispute command conflicts with the current case' },
        { status: 409 },
      ),
    );
    await expect(withdrawDispute(7)).rejects.toThrow(
      'Dispute command conflicts with the current case',
    );
  });
});

describe('decideResolution', () => {
  it('posts to the approve and reject routes with relative URLs and no body', async () => {
    fetchMock.mockImplementation(async () =>
      Response.json({ id: 7, status: 'RESOLVED' }),
    );
    expect(await decideResolution(7, 'approve')).toEqual({
      id: 7,
      status: 'RESOLVED',
    });
    await decideResolution(7, 'reject');
    expect(
      fetchMock.mock.calls.map(call => [
        call[0],
        call[1].method,
        call[1].body,
        call[1].headers['Content-Type'],
      ]),
    ).toEqual([
      [
        '/api/v1/operations/disputes/7/resolution/approve',
        'POST',
        undefined,
        'application/json',
      ],
      [
        '/api/v1/operations/disputes/7/resolution/reject',
        'POST',
        undefined,
        'application/json',
      ],
    ]);
  });

  it('keeps the server message and status of a refusal', async () => {
    fetchMock.mockResolvedValue(
      Response.json(
        { message: 'A different operator must approve this resolution' },
        { status: 403 },
      ),
    );
    await expect(decideResolution(7, 'approve')).rejects.toMatchObject({
      name: 'ResolutionDecisionError',
      status: 403,
      message: 'A different operator must approve this resolution',
    });
  });

  it('survives an error body that is not JSON and an unreachable server', async () => {
    fetchMock.mockResolvedValueOnce(
      new Response('upstream exploded', { status: 502 }),
    );
    await expect(decideResolution(7, 'reject')).rejects.toMatchObject({
      status: 502,
      message: '',
    });
    fetchMock.mockRejectedValueOnce(new TypeError('offline'));
    await expect(decideResolution(7, 'reject')).rejects.toMatchObject({
      status: 0,
    });
  });
});

describe('decisionErrorMessage', () => {
  const failure = (status: number, message = '') =>
    new ResolutionDecisionError(message, status);

  it('explains the self-approval refusal and offers withdrawal', () => {
    expect(
      decisionErrorMessage(
        failure(403, 'A different operator must approve this resolution'),
        'approve',
      ),
    ).toMatch(/You proposed this resolution.*different operator.*withdraw/);
  });

  it('distinguishes the other failures', () => {
    expect(
      decisionErrorMessage(
        failure(403, 'Operations access is required'),
        'approve',
      ),
    ).toMatch(/Operations access is required/);
    expect(decisionErrorMessage(failure(409), 'approve')).toMatch(
      /no longer waiting for approval/,
    );
    expect(decisionErrorMessage(failure(404), 'reject')).toMatch(
      /no longer exists/,
    );
    expect(decisionErrorMessage(failure(401), 'reject')).toMatch(
      /session has expired/,
    );
    expect(decisionErrorMessage(failure(500), 'approve')).toBe(
      'Could not approve the resolution. Try again.',
    );
    expect(decisionErrorMessage(failure(500), 'reject')).toBe(
      'Could not reject the resolution. Try again.',
    );
    expect(decisionErrorMessage(failure(0), 'approve')).toMatch(
      /Could not reach/,
    );
    expect(decisionErrorMessage(new Error('x'), 'approve')).toMatch(
      /Could not reach/,
    );
  });
});

describe('formatMinor', () => {
  it('uses the currency exponent and never floats the minor units around', () => {
    expect(formatMinor(12345, 'AUD')).toContain('123.45');
    expect(formatMinor(500, 'JPY')).toContain('500');
    expect(formatMinor(1500, 'KWD')).toContain('1.500');
  });

  it('follows ISO 4217 where CLDR (Intl) differs', () => {
    expect(formatMinor(1500000, 'IQD')).toMatch(/IQD.*1,500\.000/);
    expect(formatMinor(12345, 'RSD')).toContain('123.45');
    expect(formatMinor(12345, 'YER')).toContain('123.45');
    expect(formatMinor(12345, 'LAK')).toContain('123.45');
    expect(formatMinor(12345, 'MGA')).toContain('123.45');
    expect(formatMinor(12345, 'SYP')).toContain('123.45');
    expect(formatMinor(12345, 'LBP')).toContain('123.45');
    expect(formatMinor(1500, 'CLP')).toContain('1,500');
  });

  it('falls back to the raw minor units for an unknown currency code', () => {
    expect(formatMinor(100, 'not-a-currency')).toBe(
      '100 not-a-currency (minor units)',
    );
  });
});
