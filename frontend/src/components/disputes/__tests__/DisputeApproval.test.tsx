import { render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import type { ReactNode } from 'react';
import DisputePage from '../DisputePage';
import { Dispute, ResolutionDecisionError } from '@/lib/api/disputes';

jest.mock(
  '@/components/auth/ProtectedRoute',
  () =>
    ({ children }: { children: ReactNode }) =>
      children,
);
jest.mock(
  '@/components/layout/AuthenticatedLayout',
  () =>
    ({ children }: { children: ReactNode }) =>
      children,
);

let operatorId = 12;
jest.mock('@/lib/auth/context', () => ({
  useAuth: () => ({ user: { id: operatorId } }),
}));

const requestDisputes = jest.fn();
const decideResolution = jest.fn();
const withdrawDispute = jest.fn();
jest.mock('@/lib/api/disputes', () => ({
  ...jest.requireActual('@/lib/api/disputes'),
  requestDisputes: (...args: unknown[]) => requestDisputes(...args),
  requestDisputesTraced: async (...args: unknown[]) => ({
    data: await requestDisputes(...args),
    traceId: '4bf92f3577b34da6a3ce929d0e0e4736',
  }),
  decideResolution: (...args: unknown[]) => decideResolution(...args),
  withdrawDispute: (...args: unknown[]) => withdrawDispute(...args),
}));

const proposed: Dispute = {
  id: 7,
  transferId: 41,
  reason: 'Not my purchase',
  status: 'OPEN',
  createdAt: '2026-03-01T00:00:00Z',
  evidenceEnabled: true,
  investigationStage: 'AWAITING_APPROVAL',
  amountMinor: 123456,
  currency: 'AUD',
  pendingResolution: {
    resolution: 'Refund in full',
    proposedBy: 8,
    proposedAt: '2026-03-02T01:02:03Z',
    amountMinor: 1,
  },
};
const ordinary: Dispute = {
  id: 9,
  transferId: 50,
  reason: 'Duplicate',
  status: 'OPEN',
  createdAt: '2026-03-01T00:00:00Z',
  evidenceEnabled: false,
  investigationStage: 'OPERATOR_REVIEW',
};

beforeEach(() => {
  operatorId = 12;
  requestDisputes
    .mockReset()
    .mockResolvedValue({ items: [proposed, ordinary], hasMore: false });
  decideResolution.mockReset();
  withdrawDispute.mockReset();
});

async function proposal() {
  render(<DisputePage operations />);
  return screen.findByRole('region', {
    name: /awaiting approval for dispute 7/i,
  });
}

it('shows who proposed, the amount and the decision, and hides the resolve form for that case', async () => {
  const section = within(await proposal());
  expect(section.getByText(/Proposed by operator #8 on/)).toBeInTheDocument();
  expect(section.getByText('Refund in full')).toBeInTheDocument();
  expect(
    section.getByText(/Transaction amount: .*1,234\.56/),
  ).toBeInTheDocument();
  expect(
    section.getByText(/Amount declared by the proposer: 1 \(minor units\)/),
  ).toBeInTheDocument();
  expect(
    section.getByRole('button', { name: 'Approve resolution' }),
  ).toBeEnabled();
  expect(
    section.getByRole('button', { name: 'Reject proposal' }),
  ).toBeEnabled();
  // The other dispute still has its resolve form; the proposed one does not.
  expect(
    screen.getAllByRole('button', { name: 'Resolve dispute' }),
  ).toHaveLength(1);
  expect(
    screen.getByText('Awaiting second operator approval'),
  ).toBeInTheDocument();
});

it('approves as a different operator, reloads, and reports the dispute as resolved', async () => {
  decideResolution.mockResolvedValue({
    ...proposed,
    status: 'RESOLVED',
    pendingResolution: undefined,
  });
  const section = within(await proposal());
  await userEvent.click(
    section.getByRole('button', { name: 'Approve resolution' }),
  );
  expect(decideResolution).toHaveBeenCalledWith(7, 'approve');
  expect(await screen.findByRole('status')).toHaveTextContent(
    'Dispute #7 was resolved with the approved resolution.',
  );
  await waitFor(() =>
    expect(requestDisputes.mock.calls.length).toBeGreaterThan(1),
  );
});

it('rejects as a different operator', async () => {
  decideResolution.mockResolvedValue({
    ...proposed,
    pendingResolution: undefined,
  });
  await userEvent.click(
    within(await proposal()).getByRole('button', { name: 'Reject proposal' }),
  );
  expect(decideResolution).toHaveBeenCalledWith(7, 'reject');
  expect(await screen.findByRole('status')).toHaveTextContent(
    'The proposal for dispute #7 was rejected. The dispute stays open.',
  );
});

it('lets the proposer withdraw but not approve their own proposal', async () => {
  operatorId = 8;
  decideResolution.mockResolvedValue({
    ...proposed,
    pendingResolution: undefined,
  });
  const section = within(await proposal());
  expect(
    section.queryByRole('button', { name: 'Approve resolution' }),
  ).not.toBeInTheDocument();
  expect(
    section.getByText(/Proposed by operator #8 \(you\)/),
  ).toBeInTheDocument();
  expect(
    section.getByText(
      /A different operator must approve it before the dispute closes/,
    ),
  ).toBeInTheDocument();
  await userEvent.click(
    section.getByRole('button', { name: 'Withdraw proposal' }),
  );
  expect(decideResolution).toHaveBeenCalledWith(7, 'reject');
  expect(await screen.findByRole('status')).toHaveTextContent(
    'Your proposal for dispute #7 was withdrawn. The dispute stays open.',
  );
});

it('shows the self-approval refusal when the server refuses', async () => {
  decideResolution.mockRejectedValue(
    new ResolutionDecisionError(
      'A different operator must approve this resolution',
      403,
    ),
  );
  const section = within(await proposal());
  await userEvent.click(
    section.getByRole('button', { name: 'Approve resolution' }),
  );
  expect(await section.findByRole('alert')).toHaveTextContent(
    /You proposed this resolution, so a different operator must approve it/,
  );
  // The buttons come back so the operator can withdraw instead.
  expect(
    section.getByRole('button', { name: 'Reject proposal' }),
  ).toBeEnabled();
});

it('shows a stale-proposal conflict and an outage as errors', async () => {
  decideResolution.mockRejectedValueOnce(
    new ResolutionDecisionError(
      'Dispute command conflicts with the current case',
      409,
    ),
  );
  const section = within(await proposal());
  const loads = requestDisputes.mock.calls.length;
  await userEvent.click(
    section.getByRole('button', { name: 'Approve resolution' }),
  );
  // The queue is reloaded so the operator sees the current state, and says why.
  expect(await screen.findByRole('status')).toHaveTextContent(
    /no longer waiting for approval/,
  );
  await waitFor(() =>
    expect(requestDisputes.mock.calls.length).toBeGreaterThan(loads),
  );
  // 404 behaves the same way.
  const region = () =>
    screen.findByRole('region', { name: /awaiting approval for dispute 7/i });
  decideResolution.mockRejectedValueOnce(new ResolutionDecisionError('', 404));
  await userEvent.click(
    within(await region()).getByRole('button', { name: 'Reject proposal' }),
  );
  await waitFor(() =>
    expect(screen.getByRole('status')).toHaveTextContent(/no longer exists/),
  );
  // An outage is shown in place and does not reload.
  const reloads = requestDisputes.mock.calls.length;
  decideResolution.mockRejectedValueOnce(new ResolutionDecisionError('', 0));
  await userEvent.click(
    within(await region()).getByRole('button', { name: 'Reject proposal' }),
  );
  expect(await within(await region()).findByRole('alert')).toHaveTextContent(
    /Could not reach the disputes service/,
  );
  expect(requestDisputes.mock.calls.length).toBe(reloads);
});

it('explains that an amount-less dispute always needs approval', async () => {
  const { amountMinor: _amount, currency: _currency, ...legacy } = proposed;
  void _amount;
  void _currency;
  requestDisputes.mockResolvedValue({ items: [legacy], hasMore: false });
  const section = within(await proposal());
  expect(
    section.getByText(
      /not recorded for this dispute, so approval is always required/,
    ),
  ).toBeInTheDocument();
});

it('says a resolution was proposed, not resolved, when the server answers with a pending proposal', async () => {
  requestDisputes.mockImplementation(async (path: string, body?: object) => {
    if (body && path.endsWith('/9/resolve'))
      return {
        ...ordinary,
        pendingResolution: { ...proposed.pendingResolution },
      };
    return { items: [ordinary], hasMore: false };
  });
  render(<DisputePage operations />);
  await userEvent.type(
    await screen.findByLabelText('Resolution summary'),
    'Refund',
  );
  await userEvent.click(
    screen.getByRole('button', { name: 'Resolve dispute' }),
  );
  expect(await screen.findByRole('status')).toHaveTextContent(
    'Resolution for dispute #9 was proposed. A different operator must approve it before the dispute closes.',
  );
});

it('keeps saying resolved for a resolution that closed the dispute', async () => {
  requestDisputes.mockImplementation(async (path: string, body?: object) => {
    if (body && path.endsWith('/9/resolve'))
      return { ...ordinary, status: 'RESOLVED' };
    return { items: [ordinary], hasMore: false };
  });
  render(<DisputePage operations />);
  await userEvent.type(
    await screen.findByLabelText('Resolution summary'),
    'Refund',
  );
  await userEvent.click(
    screen.getByRole('button', { name: 'Resolve dispute' }),
  );
  expect(await screen.findByRole('status')).toHaveTextContent(
    'Dispute #9 was resolved.',
  );
  expect(screen.getByRole('status')).toHaveTextContent('Trace: 4bf92f35');
  expect(screen.getByRole('link', { name: 'open in Jaeger' })).toHaveAttribute(
    'href',
    'http://localhost:16686/trace/4bf92f3577b34da6a3ce929d0e0e4736',
  );
});

it('lets a customer withdraw an open dispute and hides operator controls', async () => {
  requestDisputes.mockResolvedValue([
    {
      ...proposed,
      pendingResolution: undefined,
      investigationStage: 'OPERATOR_REVIEW',
    },
  ]);
  withdrawDispute.mockResolvedValue({
    ...proposed,
    status: 'WITHDRAWN',
    investigationStage: 'CLOSED',
    pendingResolution: undefined,
  });
  render(<DisputePage />);
  expect(
    await screen.findByText('Dispute #7 · Transfer #41'),
  ).toBeInTheDocument();
  expect(
    screen.queryByRole('button', { name: /approve|reject resolution/i }),
  ).not.toBeInTheDocument();
  await userEvent.click(
    screen.getByRole('button', { name: 'Withdraw dispute' }),
  );
  expect(withdrawDispute).toHaveBeenCalledWith(7);
  expect(await screen.findByRole('status')).toHaveTextContent(
    'Dispute #7 was withdrawn.',
  );
});
