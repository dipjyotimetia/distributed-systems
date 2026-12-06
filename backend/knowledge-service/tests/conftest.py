"""Test-only credentials. The service itself has no defaults for these (auth.py fails at import)."""

from __future__ import annotations

import os

os.environ.setdefault("JWT_SECRET", "banking-app-super-secret-key-change-this-in-production-256-bit")
os.environ.setdefault("KNOWLEDGE_INTERNAL_TOKEN", "local-knowledge-internal-token-0123456789")
