import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import AiReviewPanel from '../AiReviewPanel';
import HeldTransfers from '../HeldTransfers';
import { BriefView, IncidentDetail, IncidentList } from '../Incidents';

const fetchMock = jest.fn();
const originalFetch = global.fetch;
const reply = (status: number, payload?: unknown) => ({
  status,
  ok: status < 300,
  json: async () => payload,
});
beforeEach(() => {
  fetchMock.mockReset();
  global.fetch = fetchMock;
});
afterAll(() => {
  global.fetch = originalFetch;
});

const review = {
  transactionId: 5,
  riskLevel: 'HIGH',
  recommendation: 'REJECT',
  summary: 'Unusual size for this customer.',
  indicators: [
    { code: 'NEW_PAYEE', detail: 'No earlier transfers to this account' },
  ],
  workflowId: 'w',
  model: 'm',
  createdAt: '2026-12-03T00:00:00Z',
  updatedAt: '2026-12-03T00:00:00Z',
};

describe('AiReviewPanel', () => {
  it('always labels the review as advisory and renders risk, recommendation, summary and indicators', () => {
    render(<AiReviewPanel review={review as never} />);
    expect(
      screen.getByText('Advisory — the decision is yours'),
    ).toBeInTheDocument();
    expect(screen.getByText('HIGH risk')).toBeInTheDocument();
    expect(screen.getByText('Suggested: Reject')).toBeInTheDocument();
    expect(
      screen.getByText('Unusual size for this customer.'),
    ).toBeInTheDocument();
    expect(screen.getByText(/new payee/)).toBeInTheDocument();
  });

  it('says there is no review yet when there is none', () => {
    render(<AiReviewPanel review={null} />);
    expect(screen.getByText('No AI review yet')).toBeInTheDocument();
    expect(
      screen.getByText('Advisory — the decision is yours'),
    ).toBeInTheDocument();
  });
});

describe('HeldTransfers', () => {
  const context = {
    transaction: {
      id: 5,
      userId: 3,
      fromAccountId: 1,
      toAccountId: 2,
      amount: 9000,
      type: 'TRANSFER',
      status: 'HELD',
    },
    customerStats: {
      lookbackDays: 90,
      completedCount: 4,
      completedTotal: '400',
      medianAmount: '100',
      maxAmount: '200',
      heldCount: 0,
      cancelledCount: 0,
      last24hCount: 1,
      last24hTotal: '9000',
      payeePriorTransfers: 0,
    },
  };

  it('shows a 404 AI review as "No AI review yet" and keeps release/reject separate', async () => {
    fetchMock
      .mockResolvedValueOnce(reply(200, context))
      .mockResolvedValueOnce(reply(404, { code: 'NOT_FOUND' }));
    render(<HeldTransfers />);
    fireEvent.change(screen.getByLabelText('Held transaction ID'), {
      target: { value: '5' },
    });
    fireEvent.click(screen.getByRole('button', { name: 'Load transfer' }));
    expect(await screen.findByText('No AI review yet')).toBeInTheDocument();
    expect(fetchMock.mock.calls[0][0]).toBe(
      '/api/v1/transactions/admin/5/review-context',
    );
    expect(fetchMock.mock.calls[1][0]).toBe(
      '/api/v1/transactions/admin/5/ai-review',
    );
    expect(screen.getByRole('button', { name: 'Release' })).toBeInTheDocument();
  });

  it('release needs a confirmation and calls only the release endpoint', async () => {
    fetchMock
      .mockResolvedValueOnce(reply(200, context))
      .mockResolvedValueOnce(reply(200, review))
      .mockResolvedValueOnce(reply(200, {}))
      .mockResolvedValueOnce(
        reply(200, {
          ...context,
          transaction: { ...context.transaction, status: 'COMPLETED' },
        }),
      );
    render(<HeldTransfers />);
    fireEvent.change(screen.getByLabelText('Held transaction ID'), {
      target: { value: '5' },
    });
    fireEvent.click(screen.getByRole('button', { name: 'Load transfer' }));
    fireEvent.click(await screen.findByRole('button', { name: 'Release' }));
    expect(fetchMock).toHaveBeenCalledTimes(2);
    fireEvent.click(screen.getByRole('button', { name: 'Confirm release' }));
    await waitFor(() => expect(fetchMock).toHaveBeenCalledTimes(4));
    expect(fetchMock.mock.calls[2][0]).toBe(
      '/api/v1/transactions/admin/5/release',
    );
    expect(
      await screen.findByText('This transfer is no longer held.'),
    ).toBeInTheDocument();
  });
});

describe('Incidents', () => {
  const brief = {
    incidentId: 'ops-incident-ab-1',
    alertName: 'HighErrorRate',
    severity: 'critical',
    service: 'transactions-service',
    startsAt: '2026-12-03T00:00:00Z',
    summary: '5xx rate is up.',
    likelyCause: 'Database pool exhausted.',
    evidence: [
      {
        source: 'jaeger',
        title: 'Error trace',
        detail: 'timeout',
        link: 'https://jaeger.example/trace/1',
      },
      {
        source: 'loki',
        title: 'Log',
        detail: 'ERROR x',
        link: 'javascript:alert(1)',
      },
    ],
    suggestedRunbook: ['Check the connection pool', 'Restart the service'],
    generatedAt: '2026-12-03T00:05:00Z',
  };

  it('opens evidence links in a new tab without opener and drops unsafe links', () => {
    render(<BriefView brief={brief as never} />);
    const link = screen.getByRole('link', { name: 'Open in jaeger' });
    expect(link).toHaveAttribute('target', '_blank');
    expect(link.getAttribute('rel')).toContain('noopener');
    expect(
      screen.queryByRole('link', { name: 'Open in loki' }),
    ).not.toBeInTheDocument();
    expect(
      screen.getByText('Suggestions only — nothing has been run'),
    ).toBeInTheDocument();
    expect(screen.getAllByRole('checkbox')).toHaveLength(2);
  });

  it('lists incidents and shows a detail brief', async () => {
    fetchMock.mockResolvedValueOnce(
      reply(200, [
        {
          incidentId: 'ops-incident-ab-1',
          status: 'COMPLETED',
          alertName: 'HighErrorRate',
          service: 'transactions-service',
          brief,
        },
      ]),
    );
    const { unmount } = render(<IncidentList />);
    expect(
      await screen.findByRole('link', { name: 'HighErrorRate' }),
    ).toHaveAttribute('href', '/operations/incidents/ops-incident-ab-1');
    expect(fetchMock.mock.calls[0][0]).toBe('/api/v1/ops/incidents');
    unmount();

    fetchMock.mockResolvedValueOnce(
      reply(200, {
        incidentId: 'ops-incident-ab-1',
        status: 'COMPLETED',
        alertName: 'HighErrorRate',
        brief,
      }),
    );
    render(<IncidentDetail incidentId='ops-incident-ab-1' />);
    expect(
      await screen.findByText('Database pool exhausted.'),
    ).toBeInTheDocument();
  });

  it('reports a forbidden list instead of failing silently', async () => {
    fetchMock.mockResolvedValueOnce(
      reply(403, { detail: 'ADMIN role required' }),
    );
    render(<IncidentList />);
    expect(await screen.findByRole('alert')).toHaveTextContent(
      'ADMIN role required',
    );
  });
});
