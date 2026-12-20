# ResolvOS Backend (`resolvos-backend`)

ResolvOS is an enterprise-grade autonomous dispute and case resolution platform built for high-stakes financial operations. The backend handles automated case triage, deterministic multi-layer policy enforcement, AI decision arbitration with grounding citations, idempotent refund disbursement, human-in-the-loop review escalations, real-time streaming WebSocket updates, and append-only audit logging.

---

## 🏛️ Architecture & Core Design Decisions

### 1. Zero-Trust Multi-Tenancy via PostgreSQL Row-Level Security (RLS)
- **Session-scoped Tenant Isolation**: Every request binds `X-Tenant-ID` or JWT claims to a ThreadLocal `TenantContext`. The Hibernate/JPA connection interceptor sets `SET LOCAL app.current_tenant = '<tenant-id>'` on the active transaction.
- **Non-Bypassable Database Role**: All application operations connect as database role `resolvos_app`, which explicitly has `NOBYPASSRLS`. Tables (`tenants`, `customers`, `transactions`, `policies`, `policy_chunks`, `tickets`, `audit_logs`, `refunds`, `human_reviews`, etc.) enforce:
  ```sql
  ALTER TABLE tickets ENABLE ROW LEVEL SECURITY;
  ALTER TABLE tickets FORCE ROW LEVEL SECURITY;
  CREATE POLICY tenant_isolation_policy ON tickets
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);
  ```
- **Append-Only Immutability for Audit Records**: Database permissions for `resolvos_app` explicitly revoke `UPDATE` and `DELETE` on `audit_logs`:
  ```sql
  REVOKE UPDATE, DELETE ON audit_logs FROM resolvos_app;
  ```
  Attempting to alter or delete audit history fails at the database engine level.

### 2. Transactional Outbox Pattern
- State changes and outbound events (such as `RESOLVE_REQUESTED` or `RESUME_REQUESTED`) are written atomically to `outbox_events` in the same database transaction.
- `OutboxPoller` claims one event at a time with an atomic `UPDATE … FOR UPDATE SKIP LOCKED` and a five-minute lease, so several backend instances can poll the same table. If an instance dies, its event is claimed again after the lease expires. After five attempts the event and its case are marked failed, and the case can be retried.
- Delivery is **at least once**: an event can be dispatched twice if an instance dies or exceeds its lease. `ResolutionOrchestrator` skips events whose case has moved on, and refunds are idempotent per ticket.

### 3. Idempotent Execution & Race Condition Safety
- Concurrent refund requests are protected by unique constraints on `ticket_id` and pessimistic database row locks (`SELECT ... FOR UPDATE`).
- If 10 concurrent requests target the same ticket, one pays and records the refund. The others find the `SUCCESS` row and return the original refund reference.
- A refund pays exactly the amount that the enforcement check allowed or the reviewer approved. Any other amount is refused.
- Cumulative limits are enforced in `RefundService` for every path, automated or human-approved: `SUCCESS` and `PENDING` refunds on a transaction never exceed its amount, and a customer's refunds never exceed the tenant cap within the rolling period.
- A refund runs in two transactions: a `PENDING` row with its idempotency key is committed first, then the payment is sent and the row becomes `SUCCESS` or `FAILED`. After a crash or timeout the row stays `PENDING`, still counts towards the limits, and a retry sends the same key again. A declined payment is retried with a new key.
- **The payment gateway is a mock.** It moves no money and does not itself deduplicate by key. Preventing a double payment after a crash requires a real gateway that honours idempotency keys, and refunds left `PENDING` need a retry because there is no reconciliation job yet.
- The customer and transaction rows stay locked while the gateway is called, so a slow gateway delays other refunds for the same customer.

### 4. Dual-Mode Engine Gateway (Simulation vs gRPC)
- **Profile `!grpc` (Default / `sim`)**: High-fidelity in-process simulation engine that executes the 8-node DAG (`INTAKE` ➔ `VALIDATION` ➔ `POLICY_RETRIEVAL` ➔ `DECISION` ➔ `RISK` ➔ `ENFORCEMENT` ➔ `HUMAN_REVIEW` ➔ `EXECUTION`), evaluates vector embeddings for policy retrieval, computes deterministic rule enforcement, triggers real-time WebSocket events, and updates ticket status.
- **Profile `grpc`**: Activates `GrpcEngineGateway` and `BackendCallbackGrpcService` with contracts generated from `proto/resolvos/engine/v1/engine.proto` and `callback.proto` for seamless handoff to a standalone Python LangGraph engine.

### 5. Gapless WebSocket Streaming & Monotonic Event Sequencing
- Every case execution event increments a strictly monotonic sequence counter on the ticket (`eventSeq`: 1, 2, 3...).
- Broadcasts are dispatched across case-level (`/ws/cases/{id}`) and tenant-level (`/ws/tenant`) WebSocket channels with heartbeat ping frames.
- Reconnecting clients fetch a snapshot from `GET /api/tickets/{id}` containing `lastSeq`. Buffered events where `seq <= lastSeq` are discarded, ensuring zero duplicate or missing node transitions.

---

## 🛠️ Technology Stack

| Layer | Technology |
|---|---|
| **Runtime & Language** | Java 21 LTS (Adoptium OpenJDK) |
| **Framework** | Spring Boot 4.1.1 (Web, Security, Data JPA, WebSocket, Spring gRPC 1.1) |
| **Database** | PostgreSQL 16 with `pgvector` (`pgvector/pgvector:pg16`) |
| **Database Migration** | Flyway 12 (V1 through V8 migrations) |
| **Security & Auth** | Spring Security with stateless JWT (HMAC-SHA256) |
| **Inter-Service Protocol**| gRPC & Protocol Buffers (`proto3`) |
| **Realtime** | Native Spring TextWebSocketHandler with ConcurrentMap session routing |
| **Testing** | JUnit 5, AssertJ, Spring Boot Test, Testcontainers PostgreSQL |

---

## 🚀 Getting Started

### Prerequisites
- **JDK 21** or later installed.
- **Maven 3.9+** installed.
- **Docker Desktop** running (WSL2 backend on Windows).

### 1. Launch Database via Docker Compose
From the repository root or `backend/`:
```bash
docker compose up -d postgres
```
This spins up PostgreSQL 16 with `pgvector` exposed on port `5432`.

### 2. Run Database Migrations & Application
Run the Spring Boot application locally:
```bash
mvn spring-boot:run
```
By default, the server starts on `http://localhost:8080` with no profile active, which wires the simulated engine (`SimulatedEngineGateway`, active for any non-`grpc` profile), and Flyway migrations are applied automatically.

To run with the gRPC engine profile:
```bash
mvn spring-boot:run -Dspring-boot.run.profiles=grpc
```
This profile needs `SERVICE_AUTH_TOKEN`: a random secret of at least 32 characters, with the same value in the backend and the Python engine. Startup fails without it, and calls in either direction without it are refused. The callback server listens on `127.0.0.1` unless `GRPC_CALLBACK_ADDRESS` is set. The gRPC connections are not encrypted, so keep them on one host or a private network.

---

## 🧪 Running the Test Suite

Integration tests run against a real PostgreSQL 16 + pgvector instance using **Testcontainers** (no H2), so vector indices, row-level locks and RLS policies are exercised by the real database engine.

> **Known limitation:** most integration tests connect as the database owner (`resolvos_owner`), who bypasses RLS on paths without a tenant context. `RuntimeRoleIntegrationTest` covers the main workflow as `resolvos_app`; moving all tests to that role is planned work.

> **Background scheduling in tests:** integration tests set `resolvos.outbox.scheduling.enabled=false` and call `OutboxPoller` by hand, because a background poll would race them for the same events. It defaults to `true` and must stay on in deployments: it drives the outbox poller and the WebSocket keep-alive pings.

Run only the tests that need no database:
```bash
mvn test -Dtest='AuthControllerTest,JwtServiceTest,SchedulingConfigTest,RequestIdFilterTest,PolicyEnforcement*Test,ServiceTokenTest,OutboxPollerTest,PdfIngestionUnitTest,SignedUrlTenantTest,ChannelSessionsTest,WsHandshakeInterceptorTest,RefundRecoveryTest,TenantServiceTest,ResolutionOrchestratorTest,TicketRetryTest'
```

Run all tests (Docker must be running):
```bash
mvn clean verify
```

CI runs the same command on every push and pull request (`.github/workflows/ci.yml`).

### Key Integration Tests:
- `ProfileBootIntegrationTest`: Boots the full application under `dev`, `sim`, `demo`, `grpc` and `demo,grpc`, and asserts which engine path (simulated vs live gRPC) is wired.
- `SchedulingConfigTest`: Verifies background outbox polling is on by default in every profile, and off only when explicitly disabled (no database needed).
- `TenantIsolationTest` / `CustomerIsolationTest`: Verify cross-tenant isolation under RLS with a tenant context set.
- `ConcurrencyIntegrationTest`: Verifies 10 concurrent refund/resolve attempts produce exactly 1 refund row.
- `MoneyPathIntegrityIntegrationTest`: Verifies that simultaneous reviewers produce one decision, that interrupted payments are resumed, and that outbox claims and leases are exclusive.
- `AuditAppendOnlyIntegrationTest`: Verifies `UPDATE` and `DELETE` on `audit_logs` are rejected for `resolvos_app`.
- `CaseSequenceAndReconnectIntegrationTest`: Verifies monotonic sequence numbers and reconnect snapshot deduplication.
- `FrontendContractIntegrationTest`: Validates REST endpoints and WebSocket event shapes match frontend Zod schemas.
- `RuntimeRoleIntegrationTest`: Runs the workflow connected as `resolvos_app`, the role of a real deployment, so queries that row-level security would hide are noticed.
- `EngineInteropTest` / `LiveEngineWorkflowIntegrationTest`: Run against the real Python engine process with its mock model. They are skipped unless `RESOLVOS_ENGINE_PYTHON` names the Python of an engine virtual environment; the `live-engine` CI job sets it. The first needs no database.
- `GrpcAdapterIntegrationTest`: Validates empty gRPC adapter behavior under the `grpc` profile.

---

## 📡 API Endpoints Reference

### Authentication & Tenant Header
All requests must include an `Authorization: Bearer <token>` header (or use basic/demo credentials), and optionally `X-Tenant-ID` for multi-tenant context resolution.

### Tickets API
- `POST /api/tickets`: Create a new dispute ticket (Domain, customer, transaction amount, message).
- `GET /api/tickets/{id}`: Get full case detail snapshot (`lastSeq`, node run history, resolution, audit log).
- `GET /api/tickets`: List cases with pagination, search, status, and risk filters.
- `POST /api/tickets/{id}/resolve`: Manually trigger or retry resolution workflow.
- `POST /api/tickets/{id}/retry`: Retry a failed case. If a reviewer already decided it, that decision is carried out again; otherwise the workflow starts over.

### Human Review & Escalations
- `POST /api/escalations/{id}/approve`: Reviewer approves refund (with optional modified amount).
- `POST /api/escalations/{id}/reject`: Reviewer rejects refund with formal audit reasoning.
- Each escalation can be decided once. Later decisions get `409 Conflict`.

### Policies & Vector RAG
- `POST /api/policies/upload`: Upload policy PDF/text with versioning and vector chunking.
- `GET /api/policies`: List policies and versions.
- `GET /api/policies/{id}`: Get policy details and indexed chunks.

### Analytics & Security Lab
- `GET /api/metrics/summary`: Dashboard metrics for the caller's tenant. Requires a login; use `GET /actuator/health` for health checks.
- `GET /api/audit-logs`: Filterable immutable audit trail with actor type and state diffs.
- `POST /api/security-lab/run`: Execute security attack simulations (Prompt Injection, Schema Bypass, RLS Breach).
- `GET /api/security-lab/summary`: Security layer defensive efficacy summary.
- `POST /api/compare/run`: Run architectural benchmark comparing Manual, Rules-only, Pure LLM, RAG-only, and ResolvOS Hybrid.

### Realtime WebSocket Channels
Both channels require `?access_token=<access token>`: `401` without a valid token, `403` for another tenant.
- `/ws/cases/{caseId}`: Streams real-time case progression events (`NODE_STARTED`, `NODE_COMPLETED`, `HITL_REQUIRED`, `CASE_COMPLETED`).
- `/ws/tenant`: Streams tenant-wide updates, new escalations, and status changes.
