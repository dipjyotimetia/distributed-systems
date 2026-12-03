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

function decisionBody(caseId: string, approve: boolean) {
  return expect.objectContaining({
    method: 'POST',
    body: JSON.stringify({ caseId, approve }),
  });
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
    within(awaiting).queryByRole('button', { name: 'Withdraw' }),
  ).not.toBeInTheDocument();
  const review = screen.getByRole('list', { name: 'Awaiting review' });
  expect(within(review).getByText('Plain Applicant')).toBeInTheDocument();

  fetchMock
    .mockResolvedValueOnce(json(200, { id: 'case-proposal' }))
    .mockResolvedValueOnce(json(200, { cases: [plain] }));
  await userEvent.click(
    within(awaiting).getByRole('button', { name: 'Approve' }),
  );

  await waitFor(() =>
    expect(fetchMock).toHaveBeenCalledWith(
      '/api/v1/operations/kyc',
      decisionBody('case-proposal', true),
    ),
  );
  await waitFor(() =>
    expect(
      screen.queryByRole('list', { name: 'Awaiting second approval' }),
    ).not.toBeInTheDocument(),
  );
});

it('lets a different operator reject a proposal', async () => {
  asOperator(9);
  fetchMock.mockResolvedValueOnce(json(200, { cases: [proposal] }));
  render(<KycQueuePage />);
  fetchMock
    .mockResolvedValueOnce(json(200, {}))
    .mockResolvedValueOnce(json(200, { cases: [] }));

  await userEvent.click(await screen.findByRole('button', { name: 'Reject' }));

  await waitFor(() =>
    expect(fetchMock).toHaveBeenCalledWith(
      '/api/v1/operations/kyc',
      decisionBody('case-proposal', false),
    ),
  );
});

it('shows Withdraw instead of Approve to the proposer and withdraws with approve=false', async () => {
  asOperator(8);
  fetchMock.mockResolvedValueOnce(json(200, { cases: [proposal] }));
  render(<KycQueuePage />);

  expect(await screen.findByText(/Proposed by you on /)).toBeInTheDocument();
  expect(
    screen.queryByRole('button', { name: 'Approve' }),
  ).not.toBeInTheDocument();
  fetchMock
    .mockResolvedValueOnce(json(200, {}))
    .mockResolvedValueOnce(json(200, { cases: [plain] }));

  await userEvent.click(screen.getByRole('button', { name: 'Withdraw' }));

  await waitFor(() =>
    expect(fetchMock).toHaveBeenCalledWith(
      '/api/v1/operations/kyc',
      decisionBody('case-proposal', false),
    ),
  );
});

it('explains a refused self-approval', async () => {
  asOperator(9);
  fetchMock.mockResolvedValueOnce(json(200, { cases: [proposal] }));
  render(<KycQueuePage />);
  fetchMock.mockResolvedValueOnce(
    json(403, { message: 'a different operator must approve this decision' }),
  );

  await userEvent.click(await screen.findByRole('button', { name: 'Approve' }));

  expect(await screen.findByRole('alert')).toHaveTextContent(
    'You proposed this approval, so a different operator must approve it.',
  );
});

it('keeps other decision error messages from the server', async () => {
  asOperator(9);
  fetchMock.mockResolvedValueOnce(json(200, { cases: [plain] }));
  render(<KycQueuePage />);
  fetchMock.mockResolvedValueOnce(
    json(403, { message: 'operations access is required' }),
  );

  await userEvent.click(await screen.findByRole('button', { name: 'Approve' }));

  expect(await screen.findByRole('alert')).toHaveTextContent(
    'operations access is required',
  );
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
