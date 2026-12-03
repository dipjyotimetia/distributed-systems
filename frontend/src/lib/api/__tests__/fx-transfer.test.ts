import {
  describeFxFailure,
  quoteTtlMs,
  requestFxQuote,
  submitQuotedTransfer,
} from '../fx-transfer';

jest.mock('@/gen/openapi/transactions/src', () => {
  const fx = { createFxQuote: jest.fn() };
  const transactions = { transfer: jest.fn() };
  class ResponseError extends Error {
    constructor(public response: Response) {
      super('Response returned an error code');
    }
  }
  return {
    Configuration: jest.fn(),
    FxApi: jest.fn(() => fx),
    TransactionsApi: jest.fn(() => transactions),
    ResponseError,
    fx,
    transactions,
  };
});

const { fx, transactions, ResponseError } = jest.requireMock(
  '@/gen/openapi/transactions/src',
) as {
  fx: { createFxQuote: jest.Mock };
  transactions: { transfer: jest.Mock };
  ResponseError: new (response: Response) => Error;
};

// jsdom has no Response; the client only reads status and a cloned JSON body.
function problem(status: number, code?: string) {
  const response = {
    status,
    clone: () => ({
      json: async () => {
        if (!code) throw new SyntaxError('not json');
        return { code };
      },
    }),
  };
  return new ResponseError(response as unknown as Response);
}

describe('fx transfer client', () => {
  beforeEach(() => jest.clearAllMocks());

  it('asks the generated client for a quote with the typed amount', async () => {
    fx.createFxQuote.mockResolvedValue({ quoteId: 'q1' });
    await expect(
      requestFxQuote({
        sourceCurrency: 'AUD',
        targetCurrency: 'JPY',
        sourceAmount: '100.00',
      }),
    ).resolves.toEqual({ quoteId: 'q1' });
    expect(fx.createFxQuote).toHaveBeenCalledWith({
      fxQuoteRequest: {
        sourceCurrency: 'AUD',
        targetCurrency: 'JPY',
        sourceAmount: '100.00',
      },
    });
  });

  it('sends the transfer with the quote id and an idempotency key header', async () => {
    transactions.transfer.mockResolvedValue({ id: 5 });
    await submitQuotedTransfer({
      fromAccountId: 1,
      toAccountId: 2,
      amount: 100,
      description: 'rent',
      quoteId: 'q1',
      idempotencyKey: 'key-1',
    });
    expect(transactions.transfer).toHaveBeenCalledWith(
      {
        transferRequest: {
          fromAccountId: 1,
          toAccountId: 2,
          amount: 100,
          description: 'rent',
          quoteId: 'q1',
        },
      },
      { headers: { 'Idempotency-Key': 'key-1' } },
    );
  });

  it.each([
    ['FX_QUOTE_EXPIRED', 422, 'expired', true],
    ['FX_QUOTE_ALREADY_USED', 409, 'used', true],
    ['FX_QUOTE_NOT_FOUND', 404, 'not_found', true],
    ['FX_QUOTE_CURRENCY_MISMATCH', 422, 'currency_mismatch', true],
    ['FX_AMOUNT_PRECISION', 422, 'precision', false],
    ['FX_RATE_UNAVAILABLE', 422, 'rate_unavailable', false],
    ['INSUFFICIENT_FUNDS', 400, 'insufficient_funds', false],
    ['LIMIT_EXCEEDED', 422, 'limit', false],
    ['CROSS_CURRENCY_UNSUPPORTED', 422, 'quote_required', false],
  ])(
    'explains %s and says whether a new quote is needed',
    async (code, status, kind, requote) => {
      const failure = await describeFxFailure(problem(status, code));
      expect(failure.kind).toBe(kind);
      expect(failure.requote).toBe(requote);
      expect(failure.message.length).toBeGreaterThan(10);
    },
  );

  it('treats a server error as retryable and a network failure as unreachable', async () => {
    expect(await describeFxFailure(problem(503))).toMatchObject({
      kind: 'unavailable',
      requote: false,
    });
    expect(await describeFxFailure(new TypeError('network'))).toMatchObject({
      kind: 'unavailable',
      requote: false,
    });
    expect(await describeFxFailure(problem(400))).toMatchObject({
      kind: 'unknown',
    });
  });

  it('measures the quote lifetime from the quote itself', () => {
    expect(
      quoteTtlMs({
        createdAt: '2026-12-01T10:00:00Z',
        expiresAt: '2026-12-01T10:00:30Z',
      }),
    ).toBe(30_000);
    expect(
      quoteTtlMs({
        createdAt: '2026-12-01T10:00:30Z',
        expiresAt: '2026-12-01T10:00:00Z',
      }),
    ).toBe(0);
  });
});
