# Issue tracker: GitHub, split across two repos

Issues for this project live as GitHub issues in **two** repos. Use the `gh` CLI for all operations.

| Repo | Visibility | Holds |
| --- | --- | --- |
| `inquiry-dev/inquiry-planning` | private | **Everything the skills create**: wayfinder maps and decision tickets, specs, implementation tickets, research and prototype pointers. The default target. |
| `inquiry-dev/inquiry` | public | The code (this clone). Its Issues tab is open to **external reports** only. |

## Always name the repo

`gh` infers the repo from `git remote -v`, and this clone's remote is the **public** repo. So every `gh issue` and `gh api` call must name its repo explicitly:

- Planning work: `gh issue ... -R inquiry-dev/inquiry-planning`, and `gh api repos/inquiry-dev/inquiry-planning/...`.
- External reports: `gh issue ... -R inquiry-dev/inquiry`.

Never rely on the inferred default, and never use `{owner}/{repo}` placeholders in `gh api` paths: they resolve to the public repo.

## Keep planning private

The planning repo is private on purpose. Never copy its content (ticket bodies, decisions, comments, map contents) into anything public: public issues and comments, PR titles and bodies, commit messages, or files committed to this repo.

- To point at a planning ticket from public text, use the bare cross-repo reference `inquiry-dev/inquiry-planning#<n>`. Outsiders see an unlinked reference and nothing more.
- A PR here can close a planning ticket with `Closes inquiry-dev/inquiry-planning#<n>` in its body.
- Domain docs (`GLOSSARY.md`, `docs/adr/`) live in this public repo. Writing an ADR or glossary entry publishes that decision; that is intended, but check before writing one that names something still confidential.

## Conventions

Shown for the planning repo. Swap `-R inquiry-dev/inquiry` when working an external report.

- **Create an issue**: `gh issue create -R inquiry-dev/inquiry-planning --title "..." --body "..."`. Use a heredoc for multi-line bodies.
- **Read an issue**: `gh issue view <number> -R inquiry-dev/inquiry-planning --json number,title,body,labels,comments`.
- **List issues**: `gh issue list -R inquiry-dev/inquiry-planning --state open --json number,title,body,labels,comments --jq '[.[] | {number, title, body, labels: [.labels[].name], comments: [.comments[].body]}]'` with appropriate `--label` and `--state` filters.
- **Make an issue a sub-issue of a parent**: `gh issue create -R inquiry-dev/inquiry-planning --parent <parent> ...`, or `gh issue edit <parent> -R inquiry-dev/inquiry-planning --add-sub-issue <child>` afterwards. Parent and child must be in the same repo.
- **Blocking**: GitHub's **native issue dependencies**, the canonical, UI-visible representation. Add an edge with `gh issue create -R inquiry-dev/inquiry-planning --blocked-by <n>,<n> ...` or `gh issue edit <child> -R inquiry-dev/inquiry-planning --add-blocked-by <blocker>`. Fallback: `gh api --method POST repos/inquiry-dev/inquiry-planning/issues/<child>/dependencies/blocked_by -F issue_id=<blocker-db-id>`, where `<blocker-db-id>` is the blocker's numeric **database id** (`gh api repos/inquiry-dev/inquiry-planning/issues/<n> --jq .id`, _not_ the `#number` or `node_id`). A ticket is unblocked when every blocker is closed.
- **Count open blockers**: `gh api repos/inquiry-dev/inquiry-planning/issues/<n> --jq .issue_dependencies_summary.blocked_by` (open blockers only; 0 means startable). `gh issue view <n> -R inquiry-dev/inquiry-planning --json blockedBy` also lists closed blockers, so filter it: `--jq '[.blockedBy.nodes[] | select(.state == "OPEN")] | length'`.
- **Comment on an issue**: `gh issue comment <number> -R inquiry-dev/inquiry-planning --body "..."`
- **Apply / remove labels**: `gh issue edit <number> -R inquiry-dev/inquiry-planning --add-label "..."` / `--remove-label "..."`
- **Close**: post the explanation with `gh issue comment <number> -R ... --body "..."`, then `gh issue close <number> -R ...`. On an already-closed issue, `gh issue close --comment` drops the comment and still exits 0.

File issues only into these two repos. Never file into `mattpocock/skills` (the repo these skills come from).

## Pull requests as a triage surface

**PRs as a request surface: no.** _(Set to `yes` if this repo treats external PRs as feature requests; `/triage` reads this flag.)_

When set to `yes`, PRs in the public repo run through the same labels and states as issues, using the `gh pr` equivalents:

- **Read a PR**: `gh pr view <number> -R inquiry-dev/inquiry`, then `gh pr view <number> -R inquiry-dev/inquiry --comments` (off a TTY, `--comments` prints only the comments, not the body), and `gh pr diff <number> -R inquiry-dev/inquiry` for the diff.
- **List external PRs for triage**: `gh api --paginate 'repos/inquiry-dev/inquiry/pulls?state=open' --jq '.[] | select(.author_association | IN("OWNER","MEMBER","COLLABORATOR") | not) | {number, title, author: .user.login, author_association, labels: [.labels[].name]}'`.
- **Comment / label / close**: `gh pr comment`, `gh pr edit --add-label`/`--remove-label`, `gh pr close`, each with `-R inquiry-dev/inquiry`.

GitHub shares one number space across issues and PRs within a repo, so a bare `#42` may be either: resolve with `gh pr view 42 -R inquiry-dev/inquiry` and fall back to `gh issue view 42 -R inquiry-dev/inquiry`.

## Which repo each skill uses

- **`/wayfinder`, `/to-spec`, `/to-tickets`**, and any other skill that **publishes** an issue: the planning repo.
- **`/triage`**: incoming reports in the **public** repo. Triage them in place there, labels and all. Reports raised by the team itself go straight to the planning repo and skip triage.
- **`/implement`, `/implement-spec`**: fetch the ticket from whichever repo it lives in. Planning tickets come from the planning repo; a triaged external report labelled `ready-for-agent` stays in the public repo.

## When a skill says "publish to the issue tracker"

Create a GitHub issue in `inquiry-dev/inquiry-planning`.

## When a skill says "fetch the relevant ticket"

Read it as in **Read an issue** above, from the repo the ticket's reference names. A bare `#<n>` with no repo means the planning repo.

## Wayfinding operations

Used by `/wayfinder`. Everything lives in the planning repo. The **map** is a single issue with **child** issues as tickets.

- **Map**: a single issue labelled `wayfinder:map`, holding the Notes / Decisions-so-far / Fog body. `gh issue create -R inquiry-dev/inquiry-planning --label wayfinder:map`.
- **Child ticket**: an issue linked to the map as a GitHub sub-issue (see **Make an issue a sub-issue of a parent**). Labels: `wayfinder:<type>` (`research`/`prototype`/`grilling`/`task`). Once claimed, the ticket is assigned to the driving dev.
- **Blocking**: see **Blocking** under Conventions.
- **Frontier query**: list the map's open sub-issues, drop any with an open blocker (see **Count open blockers**) or an assignee; first in map order wins.
- **Claim**: `gh issue edit <n> -R inquiry-dev/inquiry-planning --add-assignee @me`, the session's first write.
- **Resolve**: `gh issue comment <n> -R inquiry-dev/inquiry-planning --body "<answer>"`, then `gh issue close <n> -R inquiry-dev/inquiry-planning`, then append a context pointer (gist + link) to the map's Decisions-so-far.
- **Research branches**: `/wayfinder` captures research findings on a throwaway `research/<name>` branch. Push those branches to the **planning** repo, not this public one, so the findings stay private.
