# PulseFlow Agent foundation

This Python 3.11 service has one Pydantic AI Growth Investigation Agent connected to Java's seven [read-only internal tools](../docs/agent/agent-tool-contract.md). Phase 4 persists investigations, Evidence, Hypotheses, visible messages and Diagnoses in a separate Agent schema. See the [workspace contract](../docs/agent/agent-workspace-persistence.md). Java remains the authority for all business data and writes.

## Local setup

For the independent WorkBuddy stdio adapter, follow the [Windows demo and acceptance guide](../docs/ai-delivery/02-ai-solution-and-integration.md#2-一键启动与接入).
After `uv sync --locked`, the client runs the virtual environment's Python with
`-I -m pulseflow_agent.mcp_server`. It needs only `PULSEFLOW_MCP_URL` (loopback HTTP with port)
and `PULSEFLOW_MCP_TOKEN_FILE` (absolute path to a restricted Java credential).
WorkBuddy and the investigation Agent use marketing SOP 2027-01-01.1. Build Skill 1.1.1
from the repository root with `.\scripts\workbuddy\build-skill.ps1`, verify it with
`-Check`, then import the generated ZIP in WorkBuddy. Java reads operator-bound client
scopes for every call. The demo client starts read-only and draft writes require
`draft:write`. Both entry points use the stored execution deadline for schedule status,
and neither entry point can approve or dispatch an activity.
Release the new Java and Python versions together. For a staged rollout, upgrade and check
readiness of the Python investigation service first. Keep WorkBuddy MCP disconnected during
the demo upgrade and reconnect it after startup. An old Python process rejects the new fields.
The following database, internal service and model settings apply to the investigation service.

```powershell
cd pulseflow-agent
if (-not (Test-Path .env)) { Copy-Item .env.example .env }
uv sync --locked
uv run alembic upgrade head
uv run uvicorn pulseflow_agent.main:app --host 127.0.0.1 --port 8001
```

Set `PULSEFLOW_JAVA_BASE_URL`, `PULSEFLOW_AGENT_INTERNAL_TOKEN` and `PULSEFLOW_AGENT_DATABASE_URL` even in offline mode. `GET /health/live` reports the process; `GET /health/ready` checks configuration, Agent schema and initialized runtime. Startup fails when the schema has not been migrated. `POST /internal/v1/investigations` creates a persisted investigation; `GET /internal/v1/investigations/{id}` reads it; `POST /internal/v1/investigations/{id}/follow-up` continues it with an optional `scope`. All are machine-only endpoints using the internal Token header.

`PULSEFLOW_AGENT_MODEL=test` uses Pydantic AI's offline TestModel and returns an honest insufficient-evidence result without querying Java. The dynamic-path tests use FunctionModel with mocked Java responses. For an OpenAI-compatible provider, set `PULSEFLOW_AGENT_MODEL=openai:<model>`, `PULSEFLOW_AGENT_API_KEY`, optional `PULSEFLOW_AGENT_BASE_URL`. For DeepSeek use `openai:deepseek-flash` and the approved provider base URL. Both modes apply the same local checks. Java aggregate reads require a machine token and the gateway-issued read scope.

## Validation

The [PII guardrail contract](../docs/agent/pii-guardrail-contract.md) covers local phone, email, Chinese ID and payment-card checks, nested forbidden fields, strict tool schemas and checks on free text. A detector failure stops the run. Rules can miss names, addresses and contextual personal details. Use synthetic data only. Run the locked installation and restart the Agent after an update. Preserve existing private configuration.

```powershell
uv sync --locked
uv run ruff check .
uv run mypy src tests
uv run pytest
```

CI uses offline TestModel/FunctionModel and mocked Java responses. It makes no paid model calls. The installed Pydantic AI version enforces request, tool-call and input/output token limits through `UsageLimits`; its API does not expose a cost limit. `PULSEFLOW_AGENT_MAX_COST_USD` remains reserved for a future supported implementation and is **not enforced**. The request/token limits bound runs now.

Phase 5 adds 22 fixture evaluation cases, an optional `REAL_AGENT_EVAL=true` suite, official OTel instrumentation and the machine-only `/internal/v1/agent-quality` metrics snapshot. See [evaluation and tracing](../docs/agent/agent-evaluation.md) for measurement limits and collector setup. Prompt, Tool content, credentials and SQL parameters are excluded from exported telemetry.

Phase 6 persists an evidence-backed CampaignProposal with Investigation and operator ownership. Agent tools stop at investigation and Proposal persistence. Java's authenticated `POST /api/campaign-proposals/{proposalId}/draft` reads the stored Proposal, validates ownership, Evidence, DSL and audience, then creates the Draft. The operator submits the draft and an independent approver must approve the current revision before activation. See [Proposal approval contract](../docs/agent/campaign-proposal-approval.md).
## Investigation UI and deployment

The Java-authenticated `/api/investigations` frontend now supports asynchronous investigation,
follow-up, cancellation, business SSE and human draft review. See
[production operations](../docs/agent/production-investigation.md) for the single-worker contract,
limits, Docker/Compose startup and recovery. Use `uv sync --locked` and migrate Alembic to head
before starting. Production requires a real model with its key and the dedicated Agent
MySQL schema; offline CI uses no paid provider requests.
