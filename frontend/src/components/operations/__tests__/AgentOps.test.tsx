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
  const row = (id: number) => ({
    ...context.transaction,
    id,
    timestamp: '2026-12-03T00:00:00Z',
  });
  const list = {
    items: [
      {
        transaction: row(5),
        aiReview: {
          riskLevel: 'HIGH',
          recommendation: 'REJECT',
          updatedAt: '2026-12-03T00:00:00Z',
        },
      },
      { transaction: row(4), aiReview: null },
    ],
    nextBeforeId: 4,
  };
  const urls = () => fetchMock.mock.calls.map(call => String(call[0]));

  /** Answers by URL so the mount-time list load does not shift the other mocks. */
  function route(handlers: Record<string, () => unknown>) {
    fetchMock.mockImplementation(async (url: string) => {
      const handler = handlers[url];
      return handler ? handler() : reply(404, { code: 'NOT_FOUND' });
    });
  }

  it('lists held transfers with AI risk badges and pages with beforeId', async () => {
    route({
      '/api/v1/transactions/admin/held': () => reply(200, list),
      '/api/v1/transactions/admin/held?beforeId=4': () =>
        reply(200, { items: [{ transaction: row(3) }], nextBeforeId: null }),
    });
    render(<HeldTransfers />);
    expect(await screen.findByText('HIGH risk')).toBeInTheDocument();
    expect(screen.getByText('Not reviewed yet')).toBeInTheDocument();
    expect(screen.getByText(/AI review is advisory/)).toBeInTheDocument();
    fireEvent.click(screen.getByRole('button', { name: 'Load more' }));
    expect(
      await screen.findByRole('button', { name: 'Review transfer 3' }),
    ).toBeInTheDocument();
    expect(
      screen.queryByRole('button', { name: 'Load more' }),
    ).not.toBeInTheDocument();
    expect(urls()).toContain('/api/v1/transactions/admin/held?beforeId=4');
  });

  it('shows an empty state', async () => {
    route({
      '/api/v1/transactions/admin/held': () =>
        reply(200, { items: [], nextBeforeId: null }),
    });
    render(<HeldTransfers />);
    expect(
      await screen.findByText('No transfers are waiting for review.'),
    ).toBeInTheDocument();
  });

  it('opens the detail panel from a list row; a 404 review reads "No AI review yet"', async () => {
    route({
      '/api/v1/transactions/admin/held': () => reply(200, list),
      '/api/v1/transactions/admin/4/review-context': () =>
        reply(200, {
          ...context,
          transaction: { ...context.transaction, id: 4 },
        }),
    });
    render(<HeldTransfers />);
    fireEvent.click(
      await screen.findByRole('button', { name: 'Review transfer 4' }),
    );
    expect(await screen.findByText('No AI review yet')).toBeInTheDocument();
    expect(urls()).toContain('/api/v1/transactions/admin/4/ai-review');
    expect(screen.getByRole('button', { name: 'Release' })).toBeInTheDocument();
  });

  it('can still look a transfer up by id', async () => {
    route({
      '/api/v1/transactions/admin/held': () =>
        reply(200, { items: [], nextBeforeId: null }),
      '/api/v1/transactions/admin/5/review-context': () => reply(200, context),
    });
    render(<HeldTransfers />);
    fireEvent.change(screen.getByLabelText('Held transaction ID'), {
      target: { value: '5' },
    });
    fireEvent.click(screen.getByRole('button', { name: 'Load transfer' }));
    expect(await screen.findByText('Transaction #5')).toBeInTheDocument();
  });

  it('release needs a confirmation, calls only the release endpoint and refreshes the list', async () => {
    let status = 'HELD';
    route({
      '/api/v1/transactions/admin/held': () => reply(200, list),
      '/api/v1/transactions/admin/5/review-context': () =>
        reply(200, {
          ...context,
          transaction: { ...context.transaction, status },
        }),
      '/api/v1/transactions/admin/5/ai-review': () => reply(200, review),
      '/api/v1/transactions/admin/5/release': () => {
        status = 'COMPLETED';
        return reply(200, {});
      },
    });
    render(<HeldTransfers />);
    fireEvent.click(
      await screen.findByRole('button', { name: 'Review transfer 5' }),
    );
    fireEvent.click(await screen.findByRole('button', { name: 'Release' }));
    expect(urls()).not.toContain('/api/v1/transactions/admin/5/release');
    fireEvent.click(screen.getByRole('button', { name: 'Confirm release' }));
    expect(
      await screen.findByText('This transfer is no longer held.'),
    ).toBeInTheDocument();
    expect(urls()).toContain('/api/v1/transactions/admin/5/release');
    await waitFor(() =>
      expect(
        urls().filter(url => url === '/api/v1/transactions/admin/held'),
      ).toHaveLength(2),
    );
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
