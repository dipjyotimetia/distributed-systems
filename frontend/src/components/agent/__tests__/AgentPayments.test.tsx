import {
  act,
  fireEvent,
  render,
  screen,
  waitFor,
} from '@testing-library/react';
import AgentPayments, {
  PendingApprovalsBanner,
  pollIntervalMs,
} from '../AgentPayments';

const fetchMock = jest.fn();
const originalFetch = global.fetch;

function reply(status: number, payload?: unknown) {
  return {
    status,
    ok: status >= 200 && status < 300,
    json: async () => payload,
  };
}

const pending = {
  workflowId: 'agent-pay-u7-aaa',
  status: 'AWAITING_CONFIRMATION',
  mandateId: 'm1',
  toAccountId: 22,
  amount: '250.0000',
  currency: 'AUD',
  description: 'Rent',
  createdAt: '2026-12-02T10:00:00Z',
};
const executed = {
  ...pending,
  workflowId: 'agent-pay-u7-bbb',
  status: 'EXECUTED',
  createdAt: '2026-12-03T10:00:00Z',
};
const refused = {
  ...pending,
  workflowId: 'agent-pay-u7-ccc',
  status: 'REFUSED',
  reason: 'MANDATE_PAYEE_NOT_ALLOWED',
  createdAt: '2026-12-01T10:00:00Z',
};

beforeEach(() => {
  fetchMock.mockReset();
  global.fetch = fetchMock;
});
afterAll(() => {
  global.fetch = originalFetch;
});

it('lists pending approvals first and history with humanised badges', async () => {
  fetchMock.mockResolvedValue(reply(200, [executed, refused, pending]));
  render(<AgentPayments />);
  expect(
    await screen.findByRole('button', { name: 'Approve' }),
  ).toBeInTheDocument();
  expect(screen.getByRole('button', { name: 'Decline' })).toBeInTheDocument();
  expect(screen.getByText('Executed')).toBeInTheDocument();
  expect(screen.getByText('Refused')).toBeInTheDocument();
  expect(
    screen.getByText('The payee is not allowed by the mandate'),
  ).toBeInTheDocument();
  const headings = screen
    .getAllByRole('heading', { level: 2 })
    .map(node => node.textContent);
  expect(headings).toEqual(['Awaiting your approval', 'History']);
});

it.each([
  ['Approve', 'confirm'],
  ['Decline', 'reject'],
])('%s posts to the %s route and refreshes', async (label, action) => {
  fetchMock
    .mockResolvedValueOnce(reply(200, [pending]))
    .mockResolvedValueOnce(reply(202, { ...pending, status: 'EXECUTING' }))
    .mockResolvedValueOnce(reply(200, []));
  render(<AgentPayments />);
  fireEvent.click(await screen.findByRole('button', { name: label }));
  await waitFor(() => expect(fetchMock).toHaveBeenCalledTimes(3));
  expect(fetchMock.mock.calls[1][0]).toBe(
    `/api/v1/agent/payments/agent-pay-u7-aaa/${action}`,
  );
  expect(fetchMock.mock.calls[1][1]).toEqual(
    expect.objectContaining({ method: 'POST' }),
  );
  expect(
    await screen.findByText('Nothing is waiting for you.'),
  ).toBeInTheDocument();
});

it('shows a failed decision and keeps the buttons usable', async () => {
  fetchMock
    .mockResolvedValueOnce(reply(200, [pending]))
    .mockResolvedValueOnce(
      reply(409, { detail: 'Payment is not awaiting confirmation' }),
    )
    .mockResolvedValueOnce(reply(200, [pending]));
  render(<AgentPayments />);
  fireEvent.click(await screen.findByRole('button', { name: 'Approve' }));
  expect(await screen.findByRole('alert')).toHaveTextContent(
    'not awaiting confirmation',
  );
});

it('polls every 5 seconds only while something is pending', async () => {
  jest.useFakeTimers();
  try {
    fetchMock.mockResolvedValue(reply(200, [pending]));
    render(<AgentPayments />);
    await act(async () => {
      await Promise.resolve();
    });
    expect(fetchMock).toHaveBeenCalledTimes(1);
    await act(async () => {
      jest.advanceTimersByTime(pollIntervalMs);
    });
    expect(fetchMock).toHaveBeenCalledTimes(2);

    fetchMock.mockResolvedValue(reply(200, [executed]));
    await act(async () => {
      jest.advanceTimersByTime(pollIntervalMs);
    });
    const settled = fetchMock.mock.calls.length;
    await act(async () => {
      jest.advanceTimersByTime(pollIntervalMs * 3);
    });
    expect(fetchMock).toHaveBeenCalledTimes(settled);
  } finally {
    jest.useRealTimers();
  }
});

it('the assistant banner renders only when approvals are pending', async () => {
  fetchMock.mockResolvedValueOnce(reply(200, [executed]));
  const { container, unmount } = render(<PendingApprovalsBanner />);
  await waitFor(() => expect(fetchMock).toHaveBeenCalled());
  expect(container).toBeEmptyDOMElement();
  unmount();

  fetchMock.mockResolvedValueOnce(reply(200, [pending]));
  render(<PendingApprovalsBanner />);
  expect(
    await screen.findByText('1 payment needs your approval'),
  ).toBeInTheDocument();
});
