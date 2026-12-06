# Inquiry

An agent harness SDK embedded in Android apps. The agent loop and phone-side tools run on the device.

## Agent skills

### Issue tracker

GitHub issues, split across two repos: the private `inquiry-dev/inquiry-planning` holds all planning and tickets, and this public repo's Issues take external reports only. Always pass `-R <repo>` to `gh`. See `docs/agents/issue-tracker.md`.

### Triage labels

The five default labels (`needs-triage`, `needs-info`, `ready-for-agent`, `ready-for-human`, `wontfix`), present in both repos. See `docs/agents/triage-labels.md`.

### Domain docs

Single-context: one `GLOSSARY.md` and `docs/adr/` at the repo root. See `docs/agents/domain.md`.
