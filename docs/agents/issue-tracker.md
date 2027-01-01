# Issue tracker: GitHub

Every issue for this project lives in the public repo `inquiry-dev/inquiry`: wayfinder maps and decision tickets, specs, implementation tickets, and external reports. Use the `gh` CLI for all operations. Name the repo with `-R inquiry-dev/inquiry`, or in the path for `gh api` (`repos/inquiry-dev/inquiry/...`), which has no `-R` flag.

Older records link to `inquiry-dev/inquiry-planning`, a private repo that no longer exists. Its tickets kept their numbers here, except its #1, which is now #66.

## Everything here is public

Issue bodies, comments and pushed branches are readable by anyone. Keep credentials, signing material, personal data, private device addresses and local machine paths out of them.

## Conventions

- **Create an issue**: `gh issue create -R inquiry-dev/inquiry --title "..." --body "..."`. Use a heredoc for multi-line bodies.
- **Read an issue**: `gh issue view <number> -R inquiry-dev/inquiry --json number,title,body,labels,comments`.
- **List issues**: `gh issue list -R inquiry-dev/inquiry --state open --json number,title,body,labels,comments --jq '[.[] | {number, title, body, labels: [.labels[].name], comments: [.comments[].body]}]'` with appropriate `--label` and `--state` filters.
- **Make an issue a sub-issue of a parent**: `gh issue create -R inquiry-dev/inquiry --parent <parent> ...`, or `gh issue edit <parent> -R inquiry-dev/inquiry --add-sub-issue <child>` afterwards.
- **Blocking**: GitHub's **native issue dependencies**, the canonical, UI-visible representation. Add an edge with `gh issue create -R inquiry-dev/inquiry --blocked-by <n>,<n> ...` or `gh issue edit <child> -R inquiry-dev/inquiry --add-blocked-by <blocker>`. Fallback: `gh api --method POST repos/inquiry-dev/inquiry/issues/<child>/dependencies/blocked_by -F issue_id=<blocker-db-id>`, where `<blocker-db-id>` is the blocker's numeric **database id** (`gh api repos/inquiry-dev/inquiry/issues/<n> --jq .id`, _not_ the `#number` or `node_id`). A ticket is unblocked when every blocker is closed.
- **Count open blockers**: `gh api repos/inquiry-dev/inquiry/issues/<n> --jq .issue_dependencies_summary.blocked_by` (open blockers only; 0 means startable). `gh issue view <n> -R inquiry-dev/inquiry --json blockedBy` also lists closed blockers, so filter it: `--jq '[.blockedBy.nodes[] | select(.state == "OPEN")] | length'`.
- **Comment on an issue**: `gh issue comment <number> -R inquiry-dev/inquiry --body "..."`
- **Apply / remove labels**: `gh issue edit <number> -R inquiry-dev/inquiry --add-label "..."` / `--remove-label "..."`
- **Close**: post the explanation with `gh issue comment <number> -R ... --body "..."`, then `gh issue close <number> -R ...`. On an already-closed issue, `gh issue close --comment` drops the comment and still exits 0.

File issues only into this repo. Never file into `mattpocock/skills` (the repo these skills come from).

## Pull requests as a triage surface

**PRs as a request surface: no.** _(Set to `yes` if this repo treats external PRs as feature requests; `/triage` reads this flag.)_

When set to `yes`, PRs run through the same labels and states as issues, using the `gh pr` equivalents:

- **Read a PR**: `gh pr view <number> -R inquiry-dev/inquiry`, then `gh pr view <number> -R inquiry-dev/inquiry --comments` (off a TTY, `--comments` prints only the comments, not the body), and `gh pr diff <number> -R inquiry-dev/inquiry` for the diff.
- **List external PRs for triage**: `gh api --paginate 'repos/inquiry-dev/inquiry/pulls?state=open' --jq '.[] | select(.author_association | IN("OWNER","MEMBER","COLLABORATOR") | not) | {number, title, author: .user.login, author_association, labels: [.labels[].name]}'`.
- **Comment / label / close**: `gh pr comment`, `gh pr edit --add-label`/`--remove-label`, `gh pr close`, each with `-R inquiry-dev/inquiry`.

GitHub shares one number space across issues and PRs within a repo, so a bare `#42` may be either: resolve with `gh pr view 42 -R inquiry-dev/inquiry` and fall back to `gh issue view 42 -R inquiry-dev/inquiry`.

## Team tickets and external reports

- **Team tickets** come from `/wayfinder`, `/to-spec`, `/to-tickets` or the maintainers. They skip triage.
- **External reports** are issues opened by anyone else. `/triage` works on these.
- **`/implement`, `/implement-spec`** take either kind once it is labelled `ready-for-agent`.

## When a skill says "publish to the issue tracker"

Create a GitHub issue in `inquiry-dev/inquiry`.

## When a skill says "fetch the relevant ticket"

Read it as in **Read an issue** above.

## Wayfinding operations

Used by `/wayfinder`. The **map** is a single issue with **child** issues as tickets.

- **Map**: a single issue labelled `wayfinder:map`, holding the Notes / Decisions-so-far / Fog body. `gh issue create -R inquiry-dev/inquiry --label wayfinder:map`.
- **Child ticket**: an issue linked to the map as a GitHub sub-issue (see **Make an issue a sub-issue of a parent**). Labels: `wayfinder:<type>` (`research`/`prototype`/`grilling`/`task`). Once claimed, the ticket is assigned to the driving dev.
- **Blocking**: see **Blocking** under Conventions.
- **Frontier query**: list the map's open sub-issues, drop any with an open blocker (see **Count open blockers**) or an assignee; first in map order wins.
- **Claim**: `gh issue edit <n> -R inquiry-dev/inquiry --add-assignee @me`, the session's first write.
- **Resolve**: `gh issue comment <n> -R inquiry-dev/inquiry --body "<answer>"`, then `gh issue close <n> -R inquiry-dev/inquiry`, then append a context pointer (gist + link) to the map's Decisions-so-far.
- **Research branches**: `/wayfinder` captures research findings on a throwaway `research/<name>` branch. Push them here, and link the file from the ticket.
