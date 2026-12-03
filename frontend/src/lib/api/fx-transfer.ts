import {
  Configuration,
  FxApi,
  ResponseError,
  TransactionsApi,
  type FxQuote,
  type TransactionResponse,
} from '@/gen/openapi/transactions/src';

const configuration = new Configuration({ basePath: '' });
const fxApi = new FxApi(configuration);
const transactionsApi = new TransactionsApi(configuration);

export type FxFailureKind =
  | 'expired'
  | 'used'
  | 'not_found'
  | 'currency_mismatch'
  | 'precision'
  | 'rate_unavailable'
  | 'insufficient_funds'
  | 'limit'
  | 'quote_required'
  | 'unavailable'
  | 'unknown';

export interface FxFailure {
  kind: FxFailureKind;
  message: string;
  /** The quote can no longer be used: the customer has to ask for a new one. */
  requote: boolean;
}

const REQUOTE: FxFailureKind[] = [
  'expired',
  'used',
  'not_found',
  'currency_mismatch',
];

const BY_CODE: Record<string, { kind: FxFailureKind; message: string }> = {
  FX_QUOTE_EXPIRED: {
    kind: 'expired',
    message: 'This quote has expired. Get a new quote to continue.',
  },
  FX_QUOTE_ALREADY_USED: {
    kind: 'used',
    message:
      'This quote was already used. If the transfer went through it is in your transactions; otherwise get a new quote.',
  },
  FX_QUOTE_NOT_FOUND: {
    kind: 'not_found',
    message: 'This quote could not be found. Get a new quote to continue.',
  },
  FX_QUOTE_CURRENCY_MISMATCH: {
    kind: 'currency_mismatch',
    message:
      "This quote does not match the accounts' currencies. Get a new quote to continue.",
  },
  FX_AMOUNT_PRECISION: {
    kind: 'precision',
    message:
      'That amount has more decimals than the currency allows, or converts to an amount that cannot be settled.',
  },
  FX_RATE_UNAVAILABLE: {
    kind: 'rate_unavailable',
    message: 'No exchange rate is available for these currencies right now.',
  },
  FX_SAME_CURRENCY: {
    kind: 'unknown',
    message: 'Both accounts hold the same currency, so no quote is needed.',
  },
  INSUFFICIENT_FUNDS: {
    kind: 'insufficient_funds',
    message: 'Insufficient funds for this transfer.',
  },
  LIMIT_EXCEEDED: {
    kind: 'limit',
    message: 'This transfer is over one of your transfer limits.',
  },
  CROSS_CURRENCY_UNSUPPORTED: {
    kind: 'quote_required',
    message:
      'Accounts in different currencies need an exchange rate quote. Get a quote first.',
  },
};

/** Turns a failed quote or transfer call into a message the customer can act on. */
export async function describeFxFailure(error: unknown): Promise<FxFailure> {
  if (error instanceof ResponseError) {
    let code: string | undefined;
    try {
      const body: unknown = await error.response.clone().json();
      if (
        body &&
        typeof body === 'object' &&
        typeof (body as { code?: unknown }).code === 'string'
      ) {
        code = (body as { code: string }).code;
      }
    } catch {
      // A body that is not JSON carries no code.
    }
    const known = code ? BY_CODE[code] : undefined;
    if (known) return { ...known, requote: REQUOTE.includes(known.kind) };
    if (error.response.status >= 500) {
      return {
        kind: 'unavailable',
        message:
          'The service is temporarily unavailable. Nothing was sent twice; try again in a moment.',
        requote: false,
      };
    }
    return {
      kind: 'unknown',
      message:
        'The transfer could not be completed. Check the details and try again.',
      requote: false,
    };
  }
  return {
    kind: 'unavailable',
    message:
      'The service could not be reached. Nothing was sent twice; try again in a moment.',
    requote: false,
  };
}

export function requestFxQuote(params: {
  sourceCurrency: string;
  targetCurrency: string;
  sourceAmount: string;
}): Promise<FxQuote> {
  return fxApi.createFxQuote({ fxQuoteRequest: params });
}

/**
 * Sends the transfer with the quote id. The idempotency key belongs to the quote: retrying the same confirmation
 * after a lost response replays the first result instead of consuming another quote.
 */
export function submitQuotedTransfer(params: {
  fromAccountId: number;
  toAccountId: number;
  amount: number;
  description?: string;
  quoteId: string;
  idempotencyKey: string;
}): Promise<TransactionResponse> {
  const { idempotencyKey, ...transferRequest } = params;
  return transactionsApi.transfer(
    { transferRequest },
    { headers: { 'Idempotency-Key': idempotencyKey } },
  );
}

/**
 * Milliseconds the quote stays valid, measured by the browser's own clock from the moment the quote arrived so
 * that clock skew between server and browser cannot shorten or extend it.
 */
export function quoteTtlMs(
  quote: Pick<FxQuote, 'createdAt' | 'expiresAt'>,
): number {
  return Math.max(0, Date.parse(quote.expiresAt) - Date.parse(quote.createdAt));
}
