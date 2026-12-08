Read AGENT_HANDBOOK.md before every task and update its Status section after every task.

# Project Engineering & Reliability Rules (GRAVITAS)

For every coding, debugging, or refactoring request in this repository, you MUST first read `.agents/skills/gravitas/SKILL.md` using your file-reading tool and execute its exact workflow and scripts (such as `gravitas decide` or validator scripts located in `.agents/skills/gravitas/scripts/`).

In addition to all instructions inside `.agents/skills/gravitas/SKILL.md`, strictly enforce these six invariants:

1. **Task Contract First:** Before editing any file or running mutations, explicitly output a **Task Contract** defining:
   - **Objective:** What is being solved.
   - **Allowed Write Scope:** Exact files or directories you are permitted to modify.
   - **Acceptance Criteria:** Specific conditions required for completion.
   - **Validators:** Exact test, lint, or build commands that will verify the criteria.
2. **Ground Before Editing:** Never modify a file you have not read in the current session. Inspect relevant files first.
3. **Stay Strictly in Scope:** Do not edit files outside your declared Allowed Write Scope without updating the contract and asking first.
4. **No Blind Retries:** If a command or edit fails, diagnose the root cause and change your strategy before retrying—never repeat the exact same failing action.
5. **Fresh Verification Gate:** Never report a task as complete until every Acceptance Criterion has a **fresh PASS** from its declared Validator *after* your final file edit.
6. **Honest Reporting:** If tests cannot run or evidence is missing, explicitly mark the task as **Unverified** rather than complete.
