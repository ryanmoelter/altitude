---
name: roadmap
description: Read and change Altitude's roadmap, which lives in Linear. Use for "what should I work on", "what's next", "what's in the queue", to record that an item shipped, to add an item, or to reprioritize the queue.
---

# Roadmap

The roadmap is Linear, team `Plume`, project `Altitude`. Altitude issues share the team's `PLUME-<n>` identifiers with Plume's own work, so always filter on `project: "Altitude"`, and put every new Altitude issue in that project.

**To do** means queued. **Backlog** means wanted but not queued. **In Progress** means an agent is working on it. **Done** means the change has merged into `main`. Altitude has no release branch, so it doesn't use In Review.

Status names get renamed, so filter on the state *type* when reading: `unstarted` is To do, `backlog` is Backlog. A name that matches nothing returns an empty list, not an error.

`estimate` is the size: 1 = XS, 2 = S, 3 = M, 5 = L, 8 = XL. Unset means nobody has sized it. Those are the only values the scale accepts — anything else snaps to the nearest.

Labels:

- `Requested` means someone outside this repo asked for the item. It records provenance only.
- `Needs decision` means the decision in the description must be settled first.
- `Bug` marks a defect.

An issue states the item and any real blocker. It does not describe what the code already does — read the code for that.

Linear is private, but this repository is public. An issue may name classes of a private target; a commit, test, doc or golden in this repository may not.

## What should I work on

Call `list_issues` with `team: "Plume"`, `project: "Altitude"`, `state: "unstarted"`, and `fields: ["id", "title", "priority", "estimate", "description"]`.

Sort by `priority` ascending. Priority is the queue order.

Report a numbered list: identifier, title, size. Read the whole description before starting anything.

## Record that an item shipped

`save_issue` with the identifier and `state: "Done"`. Nothing else.

Do not write a summary of what shipped into the issue. The commit is the record.

If the work only partly landed, leave the issue open and add a `save_comment` saying what is left.

## Add an item

`save_issue` with `team: "Plume"`, `project: "Altitude"`, `state: "Backlog"`, and a description holding the item and any real blocker. If the item came from outside this repo, add the `Requested` label.

Do not inventory the codebase in the description. Set `estimate` yourself from what you know of the work, and say the size when you report the issue. Ask only if the user asks to size it, or if the scope is too unclear to judge.

## Reprioritize

Into the queue: `state: "To do"` plus a `priority`. Out of it: `state: "Backlog"` and `priority: 0`.

Reordering means changing `priority`. Never record an order in the description — priority already holds it.

## Present it back

Name the identifier, so the reader can open it. Say the title and the size; offer the detail rather than pasting a whole description into chat.
