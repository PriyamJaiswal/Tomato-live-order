## Agent skills

### Issue tracker

GitHub Issues in `PriyamJaiswal/wdaxz` via the `gh` CLI (PRs as a request surface: off). See `docs/agents/issue-tracker.md`.

### Triage labels

Default labels (`needs-triage`, `needs-info`, `ready-for-agent`, `ready-for-human`, `wontfix`). See `docs/agents/triage-labels.md`.

### Domain docs

Single-context (`GLOSSARY.md` and `docs/adr/` at the repo root). See `docs/agents/domain.md`.

## Git workflow

Commit completed, stabilized changes in small, logical units so the repository maintains a clean, human-readable commit history:

- Only commit once a change is complete, tested/verified, and leaves the repo in a working state.
- Keep each commit focused on a single cohesive change (don't bundle unrelated edits).
- Write clear, concise commit messages describing *what* changed and *why* (imperative mood, e.g., `Add user authentication endpoint`).
- Push committed changes to GitHub (`origin`) once stabilized so remote history stays up to date.
