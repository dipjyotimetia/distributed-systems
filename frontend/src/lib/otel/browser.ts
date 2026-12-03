'use client';

let started = false;

/**
 * Browser OpenTelemetry bootstrap. Exports via same-origin /api/otel proxy
 * to avoid collector CORS issues.
 */
export async function registerBrowserOtel() {
  if (started || typeof window === 'undefined') {
    return;
  }
  if (process.env.NEXT_PUBLIC_OTEL_SDK_DISABLED === 'true') {
    return;
  }
  started = true;

  const [
    { TracerProvider, BatchSpanProcessor },
    { OTLPTraceExporter },
    { resourceFromAttributes },
    { ATTR_SERVICE_NAME, ATTR_SERVICE_NAMESPACE },
    { ZoneContextManager },
    { registerInstrumentations },
    { FetchInstrumentation },
    { XMLHttpRequestInstrumentation },
    { W3CTraceContextPropagator },
    api,
  ] = await Promise.all([
    import('@opentelemetry/sdk-trace'),
    import('@opentelemetry/exporter-trace-otlp-http'),
    import('@opentelemetry/resources'),
    import('@opentelemetry/semantic-conventions'),
    import('@opentelemetry/context-zone'),
    import('@opentelemetry/instrumentation'),
    import('@opentelemetry/instrumentation-fetch'),
    import('@opentelemetry/instrumentation-xml-http-request'),
    import('@opentelemetry/core'),
    import('@opentelemetry/api'),
  ]);

  api.propagation.setGlobalPropagator(new W3CTraceContextPropagator());

  const exporter = new OTLPTraceExporter({
    url: '/api/otel',
  });
  const provider = new TracerProvider({
    resource: resourceFromAttributes({
      [ATTR_SERVICE_NAME]: 'frontend-browser',
      [ATTR_SERVICE_NAMESPACE]: 'banking-app',
    }),
    spanProcessors: [new BatchSpanProcessor({ exporter })],
  });
  api.context.setGlobalContextManager(new ZoneContextManager().enable());
  api.trace.setGlobalTracerProvider(provider);

  registerInstrumentations({
    instrumentations: [
      new FetchInstrumentation({
        propagateTraceHeaderCorsUrls: [/.*/],
        clearTimingResources: true,
      }),
      // axios (lib/api/client.ts) uses XHR, not fetch: without this those calls had no browser
      // span and sent no traceparent, so they started a fresh trace on the server.
      new XMLHttpRequestInstrumentation({
        propagateTraceHeaderCorsUrls: [/.*/],
        clearTimingResources: true,
        ignoreUrls: [/\/api\/otel/],
      }),
    ],
  });
}
