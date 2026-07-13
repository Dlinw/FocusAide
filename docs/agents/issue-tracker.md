# Issue tracker: GitHub

Issues and specs for this repository live in GitHub Issues. Use the `gh` CLI for all operations and infer the repository from `git remote -v`.

## Conventions

- Create, read, update, label, comment on, and close issues with `gh issue`.
- When a skill says “publish to the issue tracker”, create a GitHub Issue.
- When a skill says “fetch the relevant ticket”, fetch the Issue body, comments, and labels.
- GitHub Issues and pull requests share one number space; resolve ambiguous references before acting.

## Pull requests as a triage surface

PRs as a request surface: no.

## Wayfinding operations

- A wayfinding map is a GitHub Issue labelled `wayfinder:map`.
- Investigation tickets are linked as sub-issues where supported.
- Blocking relationships use GitHub native issue dependencies where supported.
- If native sub-issues or dependencies are unavailable, use task lists and explicit `Blocked by:` lines.
- Claim work by assigning the Issue to the current user.
- Resolve work by recording the answer, closing the Issue, and updating the map.
