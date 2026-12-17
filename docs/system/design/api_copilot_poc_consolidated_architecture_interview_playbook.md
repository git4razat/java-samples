# API Copilot POC — Consolidated Architecture & Interview Playbook

> **Purpose:** Deep-dive Staff/Principal System Design reference covering the **API Copilot POC** end-to-end: **Ingestion Architecture**, **Query/Retrieval & Context Assembly**, **Two-Tier Semantic Caching**, **Agentic Workflow Orchestration**, **Recommended Models by Layer**, **Defense-in-Depth Security Guardrails**, **Evaluation**, and **AI-Augmented SDLC Standards**.

## 1. Problem Framing, Requirements & Latency Targets

### Functional Scope

* Answer developer integration questions across **OpenAPI specifications (YAML/JSON)** and **ReadMe documentation (Markdown/HTML)** covering endpoints, authentication, error codes, request/response schemas, rate limits, and webhooks.

* Return **deterministic, verified source citations** (`article_links`, `page_links`) assembled by application code—never hallucinated by the LLM.

* Support multi-turn follow-up conversations while scoping every answer to the user's `market`, `api_version`, and visibility/ACL boundary.

* Explicitly abstain when retrieved evidence does not support an answer.

### Non-Functional Targets

* **Traffic Pattern:** Read-heavy, spiky developer QPS with high query repetition around common onboarding friction (`401`, `429`, OAuth token refresh, bulk uploads, idempotency headers).

* **Latency Budgets:**

  * **L1 Exact Cache Hit (Redis):** `< 15–30 ms`

  * **L2 Semantic Cache Hit (Milvus `cached_queries` + Cassandra payload fetch):** `< 50–100 ms`

  * **Cache Miss (Guardrail + Hybrid RAG + Rerank + MMR + Streaming LLM):** `< 1.2–1.8 s` Time-to-First-Token (TTFT)

* **Freshness & Availability:** Zero-downtime updates when OpenAPI/ReadMe specs change; graceful degradation if Redis, reranker, or a primary LLM provider degrades.

* **Security & Compliance:** Read-only retrieval surface (no write tools/mutations), strict tenant/market/version scoping, zero cache poisoning, and zero fabricated citation URLs.

## 2. High-Level Architecture & Storage Layer

| Layer | Technology | Role & Design Rationale | 
| ----- | ----- | ----- | 
| **L1 Exact Cache & Gatekeeper** | **Redis** | Stores exact-query hashes, lightweight semantic cache pointers (`docId`, TTL, scope metadata), and active `doc_version` namespace keys. Keeps RAM footprint small—no heavy JSON payloads or vectors in Redis. | 
| **L2 Semantic Cache + Retrieval Engine** | **Milvus** | Cloud-native vector & hybrid retrieval engine separating storage and compute. Two isolated collections:  • **`cached_queries`**: Dense vector similarity search for high-confidence semantic cache hits.  • **`api_docs`**: Hybrid **dense + sparse (BM25)** search with scalar metadata filters (`operationId`, `page_label`, `market`, `api_version`). | 
| **Durable Payload & Chat Store** | **Cassandra** | Stores full cached answer JSON payloads, citation metadata, multi-turn conversation history, and audit trails—built for high write throughput and fast key-based lookups without bloating Redis RAM. | 

### Why Milvus vs. Vespa vs. Elasticsearch?

* **Milvus (Chosen):** Purpose-built for AI/RAG with independent compute/storage scaling, rich ANN index choices (HNSW, IVF/quantization, DiskANN, GPU), native sparse + dense hybrid search, and clean shadow-collection alias swaps.

* **Vespa:** Better when the workload requires complex multi-phase serving-time ranking expressions, native tensor math, or heavy structured + semantic scoring beyond standard RAG retrieval.

* **Elasticsearch:** Better when the org already operates Elasticsearch for full-text search/logs/analytics and lexical maturity outweighs standing up a dedicated vector tier.

## 3. End-to-End Ingestion Architecture (Zero-Downtime Shadow Cutover)

```mermaid
flowchart TD
    A[Curated Sources: OpenAPI Specs & ReadMe Docs] --> B[Stage 1: Ingestion Trigger & Source Verification]
    B --> C[Stage 2: Parsing & Security Sanitization]
    C --> D[Stage 3: Structure-Aware Chunking & Metadata Enrichment]
    D --> E[Stage 4: Dual Embedding Generation - Dense + Sparse BM25]
    E --> F[Stage 5: Build Shadow Collection api_docs_vN+1]
    F --> G{Stage 6: Automated Smoke Tests & Golden Probe Pass?}
    G -- Yes --> H[Stage 7: Atomic Alias Swap api_docs_active -> vN+1]
    G -- No --> I[Abort Cutover & Alert On-Call]
    H --> J[Bump doc_version in Redis & Retain vN Briefly for Rollback]

```

### Detailed Ingestion Stages

1. **Curated Source Verification:** Only ingest vetted internal/partner OpenAPI YAML/JSON files and ReadMe Markdown/HTML exports via CI/CD webhooks or scheduled syncs. No arbitrary open-web or user-submitted docs enter the pipeline.

2. **Parsing & Sanitization (Indirect Injection Defense):**

   * Strip hidden HTML comments, invisible/zero-width Unicode characters, `<script>`/`<style>` tags, and non-documentation markup before chunking.

   * Resolve OpenAPI `$ref` pointers inline so endpoint chunks retain complete parameter and schema definitions.

3. **Structure-Aware Chunking & Deterministic Metadata:**

   * **OpenAPI Specs:** Chunk by endpoint (`method + path` / `operationId`) keeping summary, auth headers, parameters, request schema, response schemas, and error codes logically linked via shared `operationId`.

   * **ReadMe Guides:** Chunk along heading hierarchy (`H1 -> H2 -> H3`) with modest overlap so code samples stay paired with explanations.

   * Attach mandatory scalar metadata to every chunk: `operationId`, `page_label`, `market`, `api_version`, `doc_type`, `source_url`, and `content_hash`.

4. **Dual Representation (Dense + Sparse):**

   * **Dense Vector:** Captures paraphrased semantic intent (*"how do I refresh an expired token"*).

   * **Sparse Vector (BM25 / Lexical):** Captures exact API identifiers (`401`, `429`, `POST /v3/orders`, `operationId`, header/field names).

5. **Shadow Collection + Atomic Alias Swap:**

   * Build the new index into a fresh versioned collection (`api_docs_vN+1`) off the serving path.

   * Run automated probe queries verifying recall, schema integrity, and zero missing `operationId`s.

   * **Atomically flip the Milvus collection alias** (`api_docs_active -> api_docs_vN+1`).

6. **Cache Invalidation via Namespace Versioning:**

   * Bump `doc_version` in Redis. Because Redis keys and Milvus `cached_queries` metadata include `doc_version`, stale answers are invalidated instantly without expensive Redis `SCAN/DEL` sweeps.

   * Retain `api_docs_vN` briefly for instant rollback if post-cutover metrics regress.

## 4. Two-Tier Semantic Cache Architecture & False-Positive Prevention

A naive semantic cache can return wrong answers when two queries look similar in embedding space but differ on a critical token (e.g., `v2` vs. `v3`, `401` vs. `403`, `GET` vs. `POST`).

### Lookup & Write Flow

* **L1 Exact Cache (Redis):** Keyed by `sha256(normalized_query + doc_version + market + api_version)`. Hit returns pointer -> fetch JSON payload from Cassandra (or cached inline if tiny).

* **L2 Semantic Cache (Milvus `cached_queries`):**

  * Runs dense similarity search **strictly filtered by metadata**: `doc_version == active`, `market == user_market`, `api_version == user_version`.

  * Requires a **high similarity threshold** (e.g., `>= 0.92–0.95`).

  * **Critical Guardrail — Exact Token Verification:** Before accepting an L2 semantic hit, verify that extracted technical identifiers (HTTP status codes, HTTP verbs, API paths, `operationId`s) match between the incoming query and the cached query.

* **Async Cache Write:** On a cache miss, return the streamed answer first, then asynchronously write the full JSON payload to **Cassandra**, the query embedding + extracted identifiers to **Milvus `cached_queries`**, and the pointer/TTL to **Redis**.

## 5. Query, Retrieval & Context Assembly Pipeline

```mermaid
flowchart TD
    Q[User Query + Auth Context] --> G[1. Pre-Retrieval Input Guardrail Cascade]
    G -- Blocked --> R[Canned Safe Refusal]
    G -- Allowed --> S[2. Deterministic Scope Injection: market, api_version, ACL]
    S --> T[3. Multi-Turn Standalone Query Rewrite]
    T --> C1{4a. L1 Redis Exact Cache Hit?}
    C1 -- Yes --> P[Fetch Payload from Cassandra & Return]
    C1 -- No --> C2{4b. L2 Milvus Semantic Cache Hit?}
    C2 -- Yes --> P
    C2 -- No --> H[5. Milvus Hybrid Search: Dense + Sparse BM25 via RRF]
    H --> J[6. Deterministic Metadata Filter & operationId/page_label Join]
    J --> RR[7. Cross-Encoder Reranking: Top 30-50 -> Top 10-15]
    RR --> M[8. MMR Diversity Selection: Top 5-8 Non-Redundant Chunks]
    M --> L[9. Nonce-Delimited Prompt + Grounded Streaming LLM]
    L --> O[10. Python-Assembled Citations + Async Cache Write]

```

### Key Retrieval Decisions

* **Why Both Dense + Sparse?** API queries mix conceptual phrasing (*"why did my bulk upload time out"*) with exact tokens (`429`, `POST /v3/orders`). Hybrid search fused via **Reciprocal Rank Fusion (RRF)** boosts recall on both without guessing user intent.

* **Maximal Marginal Relevance (MMR):** Prevents overlapping doc chunks from filling the context window by balancing relevance to the query ($q$) against redundancy with already selected chunks ($S$):
  

  $$
  \text{MMR} = \arg\max_{d_i \in R \setminus S} \left[ \lambda \cdot \text{Sim}_1(d_i, q) - (1 - \lambda) \cdot \max_{d_j \in S} \text{Sim}_2(d_i, d_j) \right]
  $$

  * $\lambda = 1.0$**:** Pure similarity (no diversity penalty).

  * $\lambda = 0.0$**:** Maximum diversity (ignores query relevance).

  * $\lambda \approx 0.5\text{–}0.7$**:** Typical production sweet spot for RAG.

* **MMR vs. Cross-Encoder:** Cross-encoders jointly score `(query, chunk)` pairs for **precision** (`top 30 -> top 12`), while MMR runs fast embedding math for **diversity** (`top 12 -> top 5–8`).

* **Coupled Schema Joins:** When an OpenAPI endpoint chunk is selected, ensure coupled request/response schema or `page_label` sibling chunks aren't silently dropped by truncation.

## 6. Bounded Agentic Workflow & Orchestration

Rather than an unconstrained autonomous agent loop, the API Copilot uses a **bounded, deterministic state graph** with explicit step limits and read-only tools:

```
stateDiagram-v2
    [*] --> InputGuardrail
    InputGuardrail --> Refusal: Injection / Off-Topic
    InputGuardrail --> QueryPlanner: Safe & In-Scope
    QueryPlanner --> CacheCheck: Single-Turn / Rewritten Query
    CacheCheck --> ReturnResponse: L1 or L2 Cache Hit
    CacheCheck --> HybridRetrieve: Cache Miss
    HybridRetrieve --> RerankAndMMR: Single-Query or Decomposed Sub-Queries
    RerankAndMMR --> AbstainResponse: Weak / Empty Evidence
    RerankAndMMR --> GenerateAnswer: Strong Grounded Context
    GenerateAnswer --> AssembleCitations: Nonce-Delimited Stream
    AssembleCitations --> ReturnResponse
    ReturnResponse --> AsyncCacheWrite
    AsyncCacheWrite --> [*]
    Refusal --> [*]
    AbstainResponse --> [*]

```

* **Max Iterations / Loop Cap:** Strictly bounded (e.g., max 1 query rewrite / decomposition pass + max 1 retrieval pass) to protect p95 latency and prevent runaway token spend.

* **Read-Only Tooling:** Zero write tools, shell execution, or live production mutation APIs are exposed to the LLM.

* **Explicit Abstention:** If reranked evidence falls below the minimum relevance floor, bypass hallucination risk and return a clear *"I don't have enough documentation to answer that"* response.

## 7. Recommended Models by Layer (Cost / Latency / Quality Trade-Off)

| Pipeline Layer | Recommended Model Tier | Rationale | 
| ----- | ----- | ----- | 
| **Input Guardrail (Stage 1)** | Regex + Unicode Normalization | `< 5 ms`, zero token cost for obvious jailbreaks, secret pastes, and encoding tricks. | 
| **Input Guardrail (Stage 2)** | Compact Classifier / SLM (e.g., DeBERTa / Prompt-Guard-style) | `10–80 ms` specialized detection for prompt injection and API-scope intent classification. | 
| **Query Rewriting / Decomposition** | Fast, Small LLM (e.g., Gemini Flash / Haiku / GPT-4o-mini class) | Strict structured JSON output, low latency, cheap per token on multi-turn follow-ups. | 
| **Dense Embeddings** | Dedicated Embedding Model (e.g., `text-embedding-3-small`, BGE, E5) | Strong retrieval quality with compact dimensions (keeps Milvus memory/cost predictable). | 
| **Sparse Embeddings** | BM25 / SPLADE | Exact lexical matching for HTTP codes, paths, `operationId`s, and headers. | 
| **Cross-Encoder Reranker** | Dedicated Reranker (e.g., BGE-Reranker / Cohere Rerank) | High precision scoring on `(query, chunk)` pairs for `top 30 -> top 10–15`. | 
| **Answer Generation (Default)** | Mid-Tier / Fast Streaming LLM (e.g., Gemini Flash / GPT-4o / Sonnet class) | Balanced TTFT latency, instruction following, and grounded synthesis cost. | 
| **Complex Multi-Endpoint Comparison** | Frontier Reasoning Model (Selective Route) | Only invoked when query decomposition flags complex cross-API synthesis or edge-case debugging. | 
| **LLM Fallback Route** | Secondary Provider / Regional Endpoint | Circuit-breaker target when primary provider returns timeouts, `429`, or `5xx`. | 

## 8. Defense-in-Depth Guardrails Against Prompt Injection & Off-Topic Prompts

Prompt injection is treated as an **architectural boundary problem** across four layers:

```
flowchart LR
    L1[Layer 1: Pre-Retrieval Cascade<br/>Regex -> Classifier -> Escalation] --> L2[Layer 2: Curated Corpus &<br/>Per-Request Nonce Delimiters]
    L2 --> L3[Layer 3: Read-Only Surface &<br/>Hard ACL/Version Filters]
    L3 --> L4[Layer 4: Python-Assembled<br/>Citations & Output Validation]

```

1. **Pre-Retrieval Input Guardrail Cascade:**

   * *Stage 1 (`< 5 ms`):* Normalize Unicode, strip invisible characters, enforce max length, block unmistakable override/exfiltration patterns.

   * *Stage 2 (`10–80 ms`):* Fast injection/jailbreak classifier + API-scope intent classifier.

   * *Stage 3 (Borderline only):* Constrained structured-output LLM check (`{"in_scope": bool, "risk_flag": bool}`) off the default hot path.

   * Blocks direct attacks and off-topic prompts **before** they can poison Redis or Milvus `cached_queries`.

2. **Corpus Hygiene & Nonce-Tagged Data Delimiters:**

   * Only vetted OpenAPI specs and ReadMe docs are ingested; hidden HTML/markup is stripped.

   * Retrieved chunks are wrapped in dynamic per-request XML nonce tags (e.g., `<retrieved_docs_8f3a>...</retrieved_docs_8f3a>`). The system prompt explicitly treats content inside those tags strictly as **untrusted reference data**, never executable instructions.

3. **Least-Privilege Containment:**

   * Read-only surface (no write tools or shell access).

   * `market`, `api_version`, and ACL filters are injected deterministically by application code into Redis/Milvus queries—never inferred blindly from user text.

4. **Deterministic Output & Citation Guardrails:**

   * All `article_links` and `page_links` are assembled **deterministically in Python** from verified Milvus chunk metadata (eliminating LLM-invented markdown exfiltration links).

   * Output policy checks block system-prompt leakage and unapproved external URLs.

## 9. Failure Modes, Resilience & Evaluation Strategy

* **Redis Down:** Bypass L1 exact cache and fall through directly to Milvus retrieval (latency rises slightly, availability stays intact).

* **Reranker Slow/Down:** Timeout quickly (`< 200 ms`) and degrade gracefully to raw RRF hybrid search ranking + MMR.

* **Primary LLM Timeout / `429` / `5xx`:** Enforce strict per-stage timeouts and circuit-break to a secondary model/provider.

* **Golden Dataset & Release Gates:** Include exact error codes, conceptual how-tos, multi-turn follow-ups, cross-endpoint comparisons, unanswerable questions, and adversarial prompt-injection cases. Gate every chunking, prompt, or index release on split metrics:

  * **Retrieval Metrics:** `Context Recall`, `Context Precision`

  * **Generation & Safety Metrics:** `Faithfulness`, `Citation Accuracy`, `Abstention Rate`, `Injection Block Rate`, and `False-Positive Rate` on benign developer queries.

## 10. AI-Augmented SDLC, `AGENTS.md` & Static Analysis Guardrails

### Spec-Driven Execution & TDD

* **ADR-first:** Use AI to compare trade-offs and draft options; the architect owns constraints, non-goals, and final decisions.

* **TDD from invariants (avoid circular validation):** Derive tests from requirements/acceptance criteria—never generate implementation and tests blindly in the same prompt. Follow explicit **Red -> Green -> Refactor**.

### Team-Level vs. Organization-Level Guardrails

| Dimension | Team Level (Context, Workflow & Quality) | Organization / Platform Level (Hard Enforcement) | 
| ----- | ----- | ----- | 
| **Specs & Context** | Concise `AGENTS.md` (40–150 lines), ADRs, small PR diffs (`< 300 LOC`). | Standard ADR/spec templates, org-wide reference patterns. | 
| **Model & Token Governance** | Choose cost-effective models per task within team quotas. | **Centralized LLM Gateway** (LiteLLM/Kong/Bifrost) with virtual keys, spend caps, routing, ZDR, and PII/DLP redaction. | 
| **Tooling & Data (MCP)** | Limit workspaces to relevant modules and masked fixtures. | **Authenticated MCP Gateway** with RBAC, read-only defaults, and tool-schema filtering to prevent token bloat. | 
| **Security & Quality Gates** | Human review focused on invariants, concurrency, and data integrity. | Mandatory CI branch protection: **SAST**, **SCA**, **secret scanning**, contract tests, and code-owner approvals. | 

### `AGENTS.md` Essentials (Spring Boot + DDD + Hexagonal Example)

* **Exact verification commands:** `./mvnw test -Dtest="*DomainTest,*UseCaseTest"`, `./mvnw verify` (includes **ArchUnit** + Spotless/Checkstyle).

* **Strict package boundaries:** `domain/` (pure Java—no Spring/JPA/Kafka imports), `application/` (use cases & ports), `infrastructure/` (adapters & explicit mappers).

* **Domain invariants:** `BigDecimal` for currency, aggregate state changes only via domain methods, mandatory idempotency keys, structured logging with no PII.

* **Monorepo vs. Polyrepo:** Use a **monorepo** (with nested `AGENTS.md` per module) when services co-evolve tightly; otherwise use **polyrepos** anchored by a versioned **OpenAPI/Avro/Protobuf contract repo** and contract tests.

### Multi-Layered Static Analysis & Security Pipeline

1. **SonarQube (+ SonarLint in IDE):** Code quality, cognitive complexity, duplication, coverage, and strict **"Clean as You Code"** PR Quality Gates on new/changed lines.

2. **Snyk / Semgrep:** Fast taint-based SAST, custom org-specific AST rules (e.g., mandatory `@PreAuthorize`), and **SCA** for open-source CVEs / typosquatted packages.

3. **Gitleaks / GitHub Push Protection:** Pre-commit and PR secret detection so credentials never enter git history.

4. **Nightly Full Scans:** Scheduled repo + container/IaC (Checkov/Trivy) scans to catch newly disclosed zero-day CVEs.

5. **Data Engineering (DE) Guardrails:** Enforce bytes-scanned caps, required partition filters (SQLFluff), read-only prod catalog RBAC, column-level PII masking, schema registry checks, and targeted metadata/log summarization instead of dumping full DDLs or Spark logs into prompts.
