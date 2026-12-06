# Multi-stage build for Next.js frontend
FROM --platform=$BUILDPLATFORM node:26.13.1-slim AS builder

WORKDIR /app

# Copy package files
COPY package*.json ./

# Install dependencies
RUN npm ci --no-audit --no-fund

# Copy source code
COPY . .

# Set production environment for optimal build
ENV NODE_ENV=production

# Browser-side link target for "open in Jaeger" (not a secret). NEXT_PUBLIC_* values are
# inlined at build time, so override it with --build-arg for deployments.
ARG NEXT_PUBLIC_JAEGER_URL=http://localhost:16686
ENV NEXT_PUBLIC_JAEGER_URL=$NEXT_PUBLIC_JAEGER_URL

# Build the application with standalone output
RUN npm run build

# Runtime image - use Alpine for Colima compatibility
FROM node:26.13.1-alpine

WORKDIR /app

# Create non-root user
RUN addgroup -g 1001 -S nodejs && \
    adduser -S nextjs -u 1001

# Copy only the standalone Next.js build
COPY --from=builder /app/.next/standalone ./
COPY --from=builder /app/.next/static ./.next/static
COPY --from=builder /app/public ./public
# Copy instrumentation.ts for OpenTelemetry
COPY --from=builder /app/src/instrumentation.ts ./src/

# Change ownership to non-root user
RUN chown -R nextjs:nodejs /app

# Switch to non-root user
USER nextjs

# Expose port
EXPOSE 3000

# Set hostname to bind to all interfaces
ENV HOSTNAME=0.0.0.0
ENV PORT=3000

# Run the application
CMD ["node", "server.js"]