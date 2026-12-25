---
name: skill-creator
description: Workflow guide for creating and improving Skills. Use when the user wants to add a skill or refine an existing one.
---

# Skill Creator

Use this workflow when the task is to create, improve, or maintain a Skill.

Skills live under `skills/<skill-id>/` in the workspace. The agent discovers them from `SKILL.md` frontmatter plus any accompanying `scripts/`, `references/`, or `assets/`.

## Core principles

1. Keep frontmatter precise and short, with a clear trigger boundary.
2. Keep the body compact and focused on execution steps.
3. Put detailed reference material in `references/` so `SKILL.md` stays lean.
4. Prefer reusable scripts or templates for repeated, error-prone operations.
5. Design for the real runtime: terminal, workspace files, built-in tools, and Android automation.

## Directory layout

Every Skill must include `SKILL.md`. Add subdirectories only when needed:

```text
skill-id/
├── SKILL.md
├── scripts/
├── references/
└── assets/
```

Create only the directories you actually need. Do not leave empty folders.

## Frontmatter rules

Keep only these fields:

```yaml
---
name: my-skill
description: Explain what problem this skill solves and when it should trigger.
---
```

Write `description` as a clear trigger contract:

- Name the task type.
- Name the trigger signal or user intent.
- Mention a specific environment or tool when that matters.

## Body guidance

The body is for the agent, not marketing copy. Prefer:

- Clear execution steps and boundary conditions
- Short decision rules
- References to specific files or directories
- Explicit error handling

Avoid long background, repeated common knowledge, and large reference dumps that belong in `references/`.

## Choosing companion resources

- `scripts/`: use when the flow is fragile, the same code would be rewritten, or output must be deterministic.
- `references/`: use for protocol notes, field layouts, or specs that should be consulted only as needed.
- `assets/`: use for templates, icons, or sample files meant to be copied or edited.

## Create and update flow

1. Identify the repeated task this Skill should solve and the typical user requests.
2. Decide what belongs in `SKILL.md` versus companion resource directories.
3. Create or update files under `skills/<skill-id>/` (id uses lowercase letters, digits, and hyphens, and matches the directory name).
4. Write a clear `description` and compact steps, adding companion resources when needed.
5. Proofread and remove obvious, repeated, or overly broad content.
6. When asked to create or change a Skill, write the actual files in the workspace instead of only describing them.
