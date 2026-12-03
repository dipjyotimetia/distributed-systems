export interface MandateFormValues {
  fromAccountId: string;
  payeeAccountIds: string;
  currency: string;
  maxAmountPerPayment: string;
  maxTotalAmount: string;
  maxUses: string;
  stepUpThreshold: string;
  validUntil: string; // datetime-local or ISO value
  purpose: string;
}

export type MandateErrors = Partial<Record<keyof MandateFormValues, string>>;

export interface MandateCreateBody {
  fromAccountId: number;
  payeeAccountIds: number[];
  currency: string;
  maxAmountPerPayment: string;
  maxTotalAmount: string;
  maxUses: number;
  stepUpThreshold?: string;
  validUntil: string;
  purpose: string;
}

const decimal = /^\d{1,15}(\.\d{1,4})?$/;
const dayMs = 24 * 60 * 60 * 1000;

export function parsePayeeIds(text: string): number[] {
  return text
    .split(/[\s,;]+/)
    .filter(Boolean)
    .map(Number);
}

/** Client-side mirror of the rules in docs/specs/ai-agents/design.md section 1.1. */
export function validateMandate(
  values: MandateFormValues,
  now: Date = new Date(),
): { errors: MandateErrors; body?: MandateCreateBody } {
  const errors: MandateErrors = {};
  const from = Number(values.fromAccountId);
  if (!Number.isSafeInteger(from) || from <= 0) {
    errors.fromAccountId = 'Choose the account the agent pays from.';
  }

  const payees = parsePayeeIds(values.payeeAccountIds);
  if (payees.length === 0) {
    errors.payeeAccountIds = 'Enter at least one payee account ID.';
  } else if (payees.some(id => !Number.isSafeInteger(id) || id <= 0)) {
    errors.payeeAccountIds =
      'Payee account IDs must be positive whole numbers.';
  } else if (payees.length > 20) {
    errors.payeeAccountIds = 'A mandate can name at most 20 payees.';
  } else if (new Set(payees).size !== payees.length) {
    errors.payeeAccountIds = 'Payee account IDs must be distinct.';
  } else if (payees.includes(from)) {
    errors.payeeAccountIds = 'The source account cannot also be a payee.';
  }

  const currency = values.currency.trim().toUpperCase();
  if (!/^[A-Z]{3}$/.test(currency)) {
    errors.currency = 'Use a 3-letter currency code such as AUD.';
  }

  const perPayment = values.maxAmountPerPayment.trim();
  const total = values.maxTotalAmount.trim();
  if (!decimal.test(perPayment) || Number(perPayment) <= 0) {
    errors.maxAmountPerPayment =
      'Enter an amount above zero with at most 4 decimals.';
  }
  if (!decimal.test(total) || Number(total) <= 0) {
    errors.maxTotalAmount =
      'Enter an amount above zero with at most 4 decimals.';
  } else if (
    !errors.maxAmountPerPayment &&
    Number(total) < Number(perPayment)
  ) {
    errors.maxTotalAmount =
      'The total cap must be at least the per-payment cap.';
  }

  const uses = Number(values.maxUses);
  if (!Number.isInteger(uses) || uses < 1 || uses > 1000) {
    errors.maxUses = 'Max uses must be a whole number from 1 to 1000.';
  }

  const stepUp = values.stepUpThreshold.trim();
  if (stepUp && !decimal.test(stepUp)) {
    errors.stepUpThreshold =
      'Enter zero or more with at most 4 decimals, or leave blank.';
  }

  const until = new Date(values.validUntil);
  if (!values.validUntil || Number.isNaN(until.getTime())) {
    errors.validUntil = 'Choose when the mandate ends.';
  } else if (until.getTime() <= now.getTime()) {
    errors.validUntil = 'The end date must be in the future.';
  } else if (until.getTime() - now.getTime() > 366 * dayMs) {
    errors.validUntil = 'A mandate can last at most 366 days.';
  }

  const purpose = values.purpose.trim();
  if (purpose.length < 1 || purpose.length > 200) {
    errors.purpose = 'Describe the purpose in 1 to 200 characters.';
  }

  if (Object.keys(errors).length > 0) return { errors };
  return {
    errors,
    body: {
      fromAccountId: from,
      payeeAccountIds: payees,
      currency,
      maxAmountPerPayment: perPayment,
      maxTotalAmount: total,
      maxUses: uses,
      ...(stepUp && { stepUpThreshold: stepUp }),
      validUntil: until.toISOString(),
      purpose,
    },
  };
}
