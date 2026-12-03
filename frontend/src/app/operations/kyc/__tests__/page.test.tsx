import { render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import type { ReactNode } from 'react';
import { useAuth } from '@/lib/auth/context';
import KycQueuePage from '../page';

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
jest.mock('@/lib/auth/context', () => ({ useAuth: jest.fn() }));

const fetchMock = jest.fn();
const originalFetch = global.fetch;

const plain = {
  id: 'case-plain',
  fullName: 'Plain Applicant',
  documentReference: 'REVIEW',
  pendingApproval: false,
  proposedBy: '0',
  proposedAt: '',
};
const proposal = {
  id: 'case-proposal',
  fullName: 'Pep Applicant',
  documentReference: 'PEP-REVIEW',
  pendingApproval: true,
  proposedBy: '8',
  proposedAt: '2026-01-02T03:04:05Z',
};

function asOperator(id: number) {
  (useAuth as jest.Mock).mockReturnValue({ user: { id } });
}

function json(status: number, body: unknown) {
  return { ok: status < 400, status, json: async () => body };
}

function decisionBody(body: Record<string, unknown>) {
  return expect.objectContaining({
    method: 'POST',
    body: JSON.stringify(body),
  });
}

function queueLoads() {
  return fetchMock.mock.calls.filter(call => call.length === 1).length;
}

beforeEach(() => {
  fetchMock.mockReset();
  global.fetch = fetchMock;
});

afterAll(() => {
  global.fetch = originalFetch;
});

it('lists proposals separately with the proposer and lets another operator approve', async () => {
  asOperator(9);
  fetchMock.mockResolvedValueOnce(json(200, { cases: [plain, proposal] }));

  render(<KycQueuePage />);

  const awaiting = await screen.findByRole('list', {
    name: 'Awaiting second approval',
  });
  expect(within(awaiting).getByText('Pep Applicant')).toBeInTheDocument();
  expect(
    within(awaiting).getByText(/Proposed by operator 8 on /),
  ).toBeInTheDocument();
  expect(
    within(awaiting).queryByRole('button', { name: /Withdraw/ }),
  ).not.toBeInTheDocument();
  const review = screen.getByRole('list', { name: 'Awaiting review' });
  expect(within(review).getByText('Plain Applicant')).toBeInTheDocument();

  fetchMock
    .mockResolvedValueOnce(json(200, { id: 'case-proposal' }))
    .mockResolvedValueOnce(json(200, { cases: [plain] }));
  await userEvent.click(
    within(awaiting).getByRole('button', { name: 'Approve Pep Applicant' }),
  );

  await waitFor(() =>
    expect(fetchMock).toHaveBeenCalledWith(
      '/api/v1/operations/kyc',
      decisionBody({
        caseId: 'case-proposal',
        approve: true,
        action: 'APPROVE_PROPOSAL',
        expectedProposedBy: '8',
      }),
    ),
  );
  await waitFor(() =>
    expect(
      screen.queryByRole('list', { name: 'Awaiting second approval' }),
    ).not.toBeInTheDocument(),
  );
});

it('lets a different operator reject a proposal with an explicit action', async () => {
  asOperator(9);
  fetchMock.mockResolvedValueOnce(json(200, { cases: [proposal] }));
  render(<KycQueuePage />);
  fetchMock
    .mockResolvedValueOnce(json(200, {}))
    .mockResolvedValueOnce(json(200, { cases: [] }));

  await userEvent.click(
    await screen.findByRole('button', {
      name: 'Reject proposal for Pep Applicant',
    }),
  );

  await waitFor(() =>
    expect(fetchMock).toHaveBeenCalledWith(
      '/api/v1/operations/kyc',
      decisionBody({
        caseId: 'case-proposal',
        approve: false,
        action: 'REJECT_PROPOSAL',
        expectedProposedBy: '8',
      }),
    ),
  );
});

it('shows Withdraw instead of Approve to the proposer and sends WITHDRAW_PROPOSAL', async () => {
  asOperator(8);
  fetchMock.mockResolvedValueOnce(json(200, { cases: [proposal] }));
  render(<KycQueuePage />);

  expect(await screen.findByText(/Proposed by you on /)).toBeInTheDocument();
  expect(
    screen.queryByRole('button', { name: /^Approve/ }),
  ).not.toBeInTheDocument();
  fetchMock
    .mockResolvedValueOnce(json(200, {}))
    .mockResolvedValueOnce(json(200, { cases: [plain] }));

  await userEvent.click(
    screen.getByRole('button', { name: 'Withdraw proposal for Pep Applicant' }),
  );

  await waitFor(() =>
    expect(fetchMock).toHaveBeenCalledWith(
      '/api/v1/operations/kyc',
      decisionBody({
        caseId: 'case-proposal',
        approve: false,
        action: 'WITHDRAW_PROPOSAL',
        expectedProposedBy: '8',
      }),
    ),
  );
});

it('sends explicit APPROVE and REJECT for ordinary cases, without an expected proposer', async () => {
  asOperator(9);
  fetchMock.mockResolvedValueOnce(json(200, { cases: [plain] }));
  render(<KycQueuePage />);
  fetchMock
    .mockResolvedValueOnce(json(200, {}))
    .mockResolvedValueOnce(json(200, { cases: [plain] }));

  await userEvent.click(
    await screen.findByRole('button', { name: 'Reject Plain Applicant' }),
  );

  await waitFor(() =>
    expect(fetchMock).toHaveBeenCalledWith(
      '/api/v1/operations/kyc',
      decisionBody({
        caseId: 'case-plain',
        approve: false,
        action: 'REJECT',
      }),
    ),
  );
});

it('explains a refused self-approval from the 403 status, not the message text', async () => {
  asOperator(9);
  fetchMock.mockResolvedValueOnce(json(200, { cases: [proposal] }));
  render(<KycQueuePage />);
  fetchMock
    .mockResolvedValueOnce(json(403, { message: 'anything the server says' }))
    .mockResolvedValueOnce(json(200, { cases: [proposal] }));

  await userEvent.click(
    await screen.findByRole('button', { name: 'Approve Pep Applicant' }),
  );

  expect(await screen.findByRole('alert')).toHaveTextContent(
    'You proposed this approval, so a different operator must approve it.',
  );
  expect(queueLoads()).toBe(2);
});

it('tells the operator the case changed on a stale action and reloads the queue', async () => {
  asOperator(8);
  fetchMock.mockResolvedValueOnce(json(200, { cases: [proposal] }));
  render(<KycQueuePage />);
  fetchMock
    .mockResolvedValueOnce(
      json(409, { message: 'case is not waiting for review' }),
    )
    .mockResolvedValueOnce(json(200, { cases: [] }));

  await userEvent.click(
    await screen.findByRole('button', {
      name: 'Withdraw proposal for Pep Applicant',
    }),
  );

  expect(await screen.findByRole('alert')).toHaveTextContent(
    'This case changed since you loaded it',
  );
  expect(queueLoads()).toBe(2);
  expect(
    screen.queryByRole('button', { name: /Withdraw/ }),
  ).not.toBeInTheDocument();
});

it('keeps other decision error messages and still reloads', async () => {
  asOperator(9);
  fetchMock.mockResolvedValueOnce(json(200, { cases: [plain] }));
  render(<KycQueuePage />);
  fetchMock
    .mockResolvedValueOnce(
      json(403, { message: 'operations access is required' }),
    )
    .mockResolvedValueOnce(json(200, { cases: [plain] }));

  await userEvent.click(
    await screen.findByRole('button', { name: 'Approve Plain Applicant' }),
  );

  expect(await screen.findByRole('alert')).toHaveTextContent(
    'operations access is required',
  );
  expect(queueLoads()).toBe(2);
});

it('disables every decision button while a decision is in flight', async () => {
  asOperator(9);
  fetchMock.mockResolvedValueOnce(json(200, { cases: [plain, proposal] }));
  render(<KycQueuePage />);
  let finish: (value: unknown) => void = () => {};
  fetchMock.mockReturnValueOnce(
    new Promise(resolve => {
      finish = resolve;
    }),
  );
  fetchMock.mockResolvedValueOnce(json(200, { cases: [] }));

  await userEvent.click(
    await screen.findByRole('button', { name: 'Approve Pep Applicant' }),
  );

  for (const name of [
    'Approve Pep Applicant',
    'Reject proposal for Pep Applicant',
    'Approve Plain Applicant',
    'Reject Plain Applicant',
  ]) {
    expect(screen.getByRole('button', { name })).toBeDisabled();
  }
  finish(json(200, {}));
  await waitFor(() => expect(queueLoads()).toBe(2));
});

it('shows the queue error when loading fails', async () => {
  asOperator(9);
  fetchMock.mockResolvedValueOnce(
    json(403, { message: 'operations access is required' }),
  );

  render(<KycQueuePage />);

  expect(await screen.findByRole('alert')).toHaveTextContent(
    'operations access is required',
  );
});
