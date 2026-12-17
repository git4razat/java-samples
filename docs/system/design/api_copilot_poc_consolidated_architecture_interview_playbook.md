# API Copilot POC — Consolidated Architecture & Interview Playbook

> **Purpose:** Reference blueprint for Staff/Principal System Design interviews covering the **API Copilot POC**, end-to-end production RAG, defense-in-depth security guardrails, and AI-augmented SDLC standards.

---

## 1. Problem Framing, Requirements & Latency Targets

### Functional Scope
* Answer developer integration questions across **OpenAPI specifications** and **ReadMe documentation** (endpoints, authentication, error codes, request/response schemas, rate limits, webhooks).
* Provide deterministic, verified source citations (`article_links`, `page_links`).
* Explicitly abstain when retrieved evidence does not support an answer.

### Non-Functional Targets
* **Traffic Pattern:** Read-heavy, spiky developer QPS with high query repetition around common onboarding issues (`401`, `429`, OAuth token refresh, bulk uploads).
* **Latency Budgets:**
  * **Cache Hit (Redis exact or Milvus semantic):** `< 50–100 ms` total.
  * **Cache Miss (Guardrail + Hybrid RAG + Streaming LLM):** `< 1.2–1.8 s` Time-to-First-Token (TTFT).
* **Freshness:** Zero-downtime updates when OpenAPI specs or ReadMe docs change.
* **Security & Compliance:** Read-only surface (no write tools), strict tenant/market/version scoping, zero fabricated citation URLs.

---

## 2. High-Level Architecture & Storage Layer

| Layer | Technology | Role & Design Rationale |
| :--- | :--- | :--- |
| **L1 Exact Cache & Gatekeeper** | **Redis** | Stores exact-query hashes, lightweight semantic cache pointers (`docId`, TTL, scope metadata), and active `doc_version` namespace keys. Keeps RAM footprint small—no heavy JSON payloads or vectors. |
| **L2 Semantic Cache + Retrieval Engine** | **Milvus** | Two isolated collections:<br>• **`cached_queries`**: Dense vector similarity search for high-confidence semantic cache hits.<br>• **`api_docs`**: Hybrid **dense + sparse (BM25)** search with scalar metadata filters (`operationId`, `page_label`, `market`, `version`). |
| **Durable Payload & Chat Store** | **Cassandra** | Stores full cached answer JSON payloads, multi-turn conversation history, and audit metadata. Optimized for fast key-based lookups and high write throughput without bloating Redis RAM. |

### Why Milvus vs. Vespa vs. Elasticsearch
* **Milvus:** Purpose-built vector/hybrid engine with cloud-native separation of storage and compute, flexible ANN indexes (HNSW, IVF/quantization, DiskANN, GPU), native `FLOAT_VECTOR` + `SPARSE_FLOAT_VECTOR` (BM25/SPLADE), and clean versioned collection/alias management.
* **Vespa:** Better when the workload requires complex multi-phase serving-time ranking expressions, native tensor math, or heavy structured business scoring beyond standard RAG.
* **Elasticsearch:** Better when the organization already operates Elasticsearch for lexical search/logs and vector scale fits comfortably without introducing a new database tier.

---

## 3. End-to-End Query Request Flow

1. **Pre-Retrieval Input Guardrail & Scope Injection**
   * Block direct prompt injection, jailbreaks, and off-topic requests early.
   * Inject `market`, `api_version`, and ACL filters deterministically from auth context (never from unvalidated user text).
2. **Standalone Query Rewriting (Multi-Turn)**
   * Rewrite follow-up questions into standalone search queries using a strict structured output schema (query + extracted filters only).
3. **Two-Tier Cache Lookup**
   * **Tier 1 (Redis):** Check exact query hash scoped by `doc_version`, `market`, and `api_version`.
   * **Tier 2 (Milvus `cached_queries`):** On miss, run dense similarity search with a strict threshold (e.g., `>= 0.92–0.95`) and exact metadata filters.
   * **Hit Path:** Fetch full JSON answer payload from **Cassandra** and return immediately.
4. **Hybrid Retrieval + Reranking (Cache Miss)**
   * Run Milvus `hybrid_search` combining **dense** (semantic intent/paraphrases) + **sparse/BM25** (exact codes like `401`/`429`, headers, `operationId`s), fused via **Reciprocal Rank Fusion (RRF)** or weighted rankers.
   * Enforce hard scalar metadata filters (`operationId`, `page_label`, `market`, `version`) so coupled request/response schemas stay intact.
   * Narrow candidates (`top 20–50`) via **Cross-Encoder Reranking** for fine-grained `(query, chunk)` precision.
   * Apply **Maximal Marginal Relevance (MMR)** to select a diverse, non-redundant `top 5–8` context set:
     $$\text{MMR} = \arg\max_{d_i \in R \setminus S} \left[ \lambda \cdot \text{Sim}_1(d_i, q) - (1 - \lambda) \cdot \max_{d_j \in S} \text{Sim}_2(d_i, d_j) \right]$$
     *(Typical RAG sweet spot: $\lambda \approx 0.5\text{–}0.7$.)*
5. **Grounded Generation & Deterministic Post-Processing**
   * Wrap retrieved chunks in per-request nonce XML delimiters (`<retrieved_docs_8f3a>...</retrieved_docs_8f3a>`).
   * Stream response strictly grounded in provided context; force explicit abstention when evidence is missing.
   * Assemble `article_links` and `page_links` **deterministically in Python** from verified Milvus chunk metadata—never let the LLM invent URLs.
6. **Async Cache Write**
   * Persist full JSON payload to Cassandra, embedding to Milvus `cached_queries`, and pointer/TTL to Redis off the critical response path.

---

## 4. Zero-Downtime Ingestion & Cache Invalidation

1. **Parsing & Cleanup:** Strip boilerplate, hidden HTML comments, invisible characters, and non-doc markup from ReadMe pages and OpenAPI specs.
2. **Structure-Aware Chunking:** Align boundaries to OpenAPI operations, Markdown headings, and schema definitions with modest overlap (~10–15%) and rich metadata (`source`, `section`, `version`, `operationId`, `page_label`, `access_scope`).
3. **Shadow Collection + Atomic Alias Swap:**
   * Build and populate a new versioned collection (`api_docs_vN+1`).
   * Run automated smoke-test probes on a golden query subset.
   * **Atomically flip the collection alias** from `api_docs_vN` to `api_docs_vN+1`.
4. **Namespace-Based Cache Invalidation:**
   * Include the active `doc_version` in Redis key prefixes and Milvus `cached_queries` metadata filters.
   * Flipping the alias immediately bypasses stale cache entries without expensive Redis `SCAN/DEL` sweeps.

---

## 5. Defense-in-Depth Security & Prompt Injection Strategy

> **Key Principle:** Query expansion and query decomposition improve **retrieval recall/precision**, not security. Prompt injection requires layered controls outside the generation prompt.

### Layer 1: 3-Stage Cascading Pre-Retrieval Input Guardrail (`< 100 ms` target)
| Stage | Latency | Mechanism | Purpose |
| :--- | :--- | :--- | :--- |
| **Stage 1: Deterministic Checks** | `< 1–5 ms` | Unicode normalization, strip zero-width chars, decode/flag Base64/hex blobs, max length, secret-paste check, hard jailbreak regexes. | Fast, zero-cost block for obvious attacks and malformed payloads. |
| **Stage 2: Lightweight Classifiers** | `~10–80 ms` | Small prompt-injection classifier (e.g., DeBERTa/Prompt-Guard style) + domain/off-topic intent classifier. | Catch paraphrased jailbreaks and out-of-scope prompts without invoking a large LLM. |
| **Stage 3: Selective LLM Escalation** | On borderlines only | Cheap/fast model with strict JSON schema (`{"in_scope": bool, "risk_flag": bool, "reason_code": str}`) and hard timeout. | Resolve ambiguous multi-turn or borderline phrasing without slowing the hot path. |

* Blocking upstream prevents **semantic cache poisoning** in Redis and Milvus.
* Security checks generally **fail closed**; track **false-positive rate** on benign developer queries containing words like *"ignore"*, *"override"*, or *"system"*.

### Layer 2: Constrained Query Rewriting
* Reformulation prompts emit only a strict JSON schema (rewritten search query + optional entities), blocking instruction hijacking.

### Layer 3: Corpus Hygiene & Indirect Injection Isolation
* Only vetted internal/partner OpenAPI specs and ReadMe docs are ingested.
* Per-request **nonce-tagged XML delimiters** isolate retrieved chunks as **untrusted reference data**, never executable instructions.

### Layer 4: Least-Privilege Containment & Output Validation
* **Read-only surface:** No write tools, shell access, or live mutation APIs attached to the LLM.
* **Application-enforced scoping:** `market`, `api_version`, and ACL filters injected by code, not prompt text.
* **Code-assembled citations:** Prevents markdown link/image data exfiltration.

---

## 6. Failure Modes, Resilience & Evaluation

### Graceful Degradation
* **Redis down:** Bypass L1 exact cache and fall through directly to Milvus retrieval.
* **Primary LLM timeout / `429` / `5xx`:** Enforce per-stage timeouts and circuit-break to a secondary model/provider.
* **Milvus weak/empty recall:** Trigger explicit abstention rather than letting the LLM hallucinate.

### Offline Evaluation & Release Gates
* Curate a **golden dataset** covering: single-fact lookups, exact error codes, multi-turn follow-ups, cross-endpoint comparisons, unanswerable questions, and adversarial prompt-injection cases.
* Gate every prompt, chunking, or index release on **split metrics**:
  * **Retrieval layer:** `Context Recall`, `Context Precision`.
  * **Generation layer:** `Faithfulness / Groundedness`, `Answer Relevance`, `Citation Accuracy`.

---

## 7. AI-Augmented SDLC & Guardrails Reference

### Core Shift: Spec-Driven Execution Bounded by Deterministic Gates
* **Development:** Small, single-responsibility diffs, contract-first design (OpenAPI/Avro/Protobuf), tight context windows.
* **TDD with AI:** Derive tests from **requirements and domain invariants** *before* generating code to avoid circular validation. Run explicit **Red -> Green -> Refactor**.
* **ADRs:** Use AI to compare trade-offs and failure modes under real constraints (QPS, latency SLAs, residency); architects own the final decision.

### Team-Level vs. Organization-Level Guardrails

| Dimension | Team Level (Context & Workflow) | Org / Platform Level (Hard Enforcement) |
| :--- | :--- | :--- |
| **Specs & Context** | Concise `AGENTS.md` (40–150 lines), nested per module in monorepos, linked ADRs. | Standard templates, approved reference architectures, contract registries. |
| **Verification** | Spec-derived TDD, ArchUnit boundary checks, scoped PRs (`< 300 LOC`). | Mandatory CI branch protection, quality/coverage gates, human code owners. |
| **Model & Cost Governance** | Task-appropriate model selection within quotas. | Centralized **LLM Gateway** (virtual keys, budgets, model routing, semantic caching, ZDR, DLP/PII redaction). |
| **Tools & Data** | Read-only local dev defaults, minimal fixtures. | Authenticated **MCP / Tool Gateway** with RBAC, tool schema filtering, secret scanning. |
| **Static Analysis & Security** | Inner-loop IDE/CLI checks (SonarLint, fast Semgrep, Spotless/Checkstyle). | PR-gated **New Code** checks (**SonarQube** quality, **Snyk/Semgrep** SAST+SCA, **Gitleaks** secrets) + nightly full scans. |

### `AGENTS.md` Essentials (Spring Boot + DDD + Hexagonal Example)
1. **Exact Copy-Pasteable Commands:** e.g., `./mvnw test -Dtest="*DomainTest,*UseCaseTest"`, `./mvnw verify`.
2. **Strict Package Boundaries:** `domain/` (pure Java—no Spring/JPA/Jackson/Kafka), `application/` (use cases & ports), `infrastructure/` (inbound/outbound adapters with explicit mapping).
3. **Domain Invariants:** e.g., `BigDecimal` for currency, state transitions only via aggregate domain methods, mandatory `Idempotency-Key` on mutating commands, structured JSON logs with no PII/tokens.
4. **Boundaries ("Never / Ask First"):** Require human approval before touching DB migrations, `pom.xml`, CI workflows, or cross-repo contracts.
5. **Cross-Repo Strategy:** Use a **monorepo** (root + nested `AGENTS.md`) for tightly coupled co-evolution, or **polyrepos** anchored by a versioned contract/schema repo (`OpenAPI`/`Avro`/`Protobuf`) + separate PRs per service.

### Data Engineering (DE) Specific Guardrails
* **Cost controls:** Enforce `maximum_bytes_billed`, statement timeouts, Spark dynamic allocation limits, and partition filters in SQL linters (SQLFluff).
* **Blast-radius protection:** Read-only RBAC on prod catalogs; block unapproved `DROP`/`TRUNCATE`/unpartitioned `MERGE` statements.
* **PII & schema safety:** Column-level masking at catalog layer + schema compatibility checks in CI.
* **Token hygiene:** Targeted metadata retrieval + deterministic root-cause stack-trace extraction instead of dumping full warehouse DDLs or multi-MB Spark logs.

---

## 8. Quick Staff/Principal Interview Soundbites

* **Why Hybrid Retrieval + Reranking:** *"Developer queries mix conceptual intent with exact tokens like `429` or `operationId`. Milvus hybrid dense + sparse (BM25) search fused with RRF catches both, while Cross-Encoder reranking and MMR keep the top 5–8 context chunks sharp and non-redundant."*
* **Prompt Injection:** *"We treat prompt injection as an architectural boundary problem: a cascading pre-retrieval guardrail blocks direct attacks and off-topic queries before the cache, curated ingestion plus per-request nonce delimiters isolate retrieved text, hard code-enforced metadata filters and zero write tools cap blast radius, and Python—not the LLM—assembles all citation links."*
* **Static Analysis in AI SDLC:** *"We pair SonarQube for maintainability and 'Clean as You Code' quality gates with Snyk/Semgrep for taint-based SAST, custom policy rules, and supply-chain SCA—plus Gitleaks for secrets. Fast inner-loop rules let the AI self-correct early while PR gates protect `main`."*