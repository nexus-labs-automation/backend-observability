# Instrument Command

Generate a comprehensive observability instrumentation plan for a backend service.

## Usage

```
/instrument [platform] [--vendor=<vendor>] [--path=<path>]
```

**Arguments:**
- `platform`: `go`, `python`, `nodejs`, `java`, `kotlin`, `rust`, `dotnet`, or `auto`
- `--vendor`: `datadog`, `prometheus`, `newrelic`, `opentelemetry`, etc.
- `--path`: Directory to analyze (for monorepos)

---

## 7-Phase Workflow

### Phase 1: Discovery

**Goal:** Understand the request

1. Create todo list for tracking
2. If platform is `auto`, detect from codebase
3. Confirm platform and vendor with user if ambiguous

### Phase 2: Codebase Analysis

**Goal:** Understand existing code and telemetry

1. Launch `codebase-analyzer` agent
2. Wait for analysis results
3. Read key files identified by agent
4. Present findings: platform, framework, existing SDKs, gaps

### Phase 3: Clarifying Questions

**Goal:** Fill in gaps before planning

Ask about:
- Critical user journeys (checkout, login, etc.)
- SLO requirements (99.9% availability?)
- Vendor preferences
- Sampling strategy preferences

**Wait for answers before proceeding.**

### Phase 4: Plan Design

**Goal:** Create instrumentation plan

Using `instrumentation-planning` skill, create plan with:
- Prioritized tiers (T0-T4)
- Specific metrics and spans
- Files to modify
- JTBD context for critical operations

Present plan and **ask for approval**.

### Phase 5: Implementation

**DO NOT START WITHOUT USER APPROVAL**

1. Read all relevant files
2. Implement following codebase conventions
3. Update todos as you progress
4. Start with T0 (Foundation), then T1, etc.

### Phase 6: Quality Review

**Goal:** Verify instrumentation quality

1. Launch `instrumentation-reviewer` agent
2. Review for anti-patterns
3. Present findings with confidence scores
4. Fix critical issues (≥90% confidence)

### Phase 7: Summary

**Goal:** Document what was accomplished

1. Mark todos complete
2. Summarize:
   - What was instrumented
   - Key decisions made
   - Files modified
   - Next steps (remaining tiers)

---

## Reference Loading

Load based on detection:
- `references/detection/platforms.md` - Platform detection
- `references/detection/frameworks.md` - Framework detection
- `references/detection/telemetry-sdks.md` - SDK detection
- `references/methodology/red-methodology.md` - After platform confirmed
- `references/platforms/{platform}/` - After platform confirmed
- `references/vendors/{vendor}/` - If vendor specified

---

## Error Handling

- **Platform detection fails**: Show directory structure, prompt for explicit platform
- **Monorepo detected**: List services, prompt for `--path`
- **Agent timeout**: Retry with smaller scope
- **No telemetry found**: Report as "greenfield", suggest starting with T0

---

## Agents Used

- `codebase-analyzer` - Phase 2: Codebase exploration
- `instrumentation-reviewer` - Phase 6: Quality review

## Skills Used

- `instrumentation-planning` - Phase 4: Plan design
- Platform-specific skills as needed during Phase 5
