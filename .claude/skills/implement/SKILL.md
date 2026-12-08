---
name: implement
description: Implement one Altitude roadmap item end to end — a Linear issue ID, a Linear URL, or a described task — in its own worktree, with fresh-agent code reviews, a run of the pipeline and the viewer on the user's review target for manual review, and then a merge into main or a PR. Use on "/implement PLUME-123", "work on PLUME-123", "implement this issue", or a task description meant to land as one change.
argument-hint: <PLUME-123 | linear URL | task description>
---

# Implement

Take one item from intake to landed. You are the **coordinator**: delegate exploring, implementing, building and reviewing to sub-agents, and keep your own context for decisions, commits, Linear and the user. The user's manual review is the one hard gate.

This repository is public. Never commit an export, a built `altitude-stack.html`, goldens of a private target, or a private target's class names in code, tests, docs or commit messages. The review target is often private, so everything it produces stays in the media folder outside the checkout.

## 0. Intake

- If the argument is a `PLUME-<n>` identifier or a `linear.app/…/issue/PLUME-<n>…` URL, fetch the issue with `get_issue`, plus its comments and attachments. If the issue isn't in the `Altitude` project, confirm with the user that it belongs here. Read the code for what already exists; the issue states only the item.
- Otherwise the argument is the spec. Ask whether to create an issue for it; the answer is usually yes. On yes, create it through the `roadmap` skill, ask the user for a size, and carry on with the new identifier.
- State your understanding in one paragraph. Ask now only if the issue leaves a load-bearing choice open; otherwise start without a plan gate.
- Move the issue to In Progress through the `roadmap` skill. Record important decisions on the issue as comments when they are made.

## 1. Worktree

- Create the worktree with `wt`: `wt cob <slug>-plume-<n> --no-tab`, then `EnterWorktree` with the path from `wt list`. `wt` branches off `main` and adds the `ryanm/` prefix.
- If the user names another base, create the branch from it with `git branch` first, then `wt co <branch> --no-tab`.
- Every read, edit, build and command stays inside the worktree. The review target's checkout, the media folder and the merge into `main` in step 6 are the only exceptions.

## 2. Implement

Delegate each step to a sub-agent. Set `model` explicitly: Sonnet for S-sized or mechanical work and for every build, test and pipeline run; Opus for M or larger, unsized work, or anything that changes the solver's semantics, the fact schema or the export schema.

Every sub-agent prompt carries:

- The worktree's absolute path, and the rule to confine all reads, edits and commands to it.
- The public-repository rule above.
- Never run `git stash`; the stash stack is shared by every worktree.
- Run builds and tests in the foreground, never through a background watcher.
- Report any commit made with `--no-gpg-sign`.
- `distress-call` exists; use it rather than guess on a decision only the user can make.

Commit as you go, following the `commit-message` skill: a one-line imperative subject, and a body that is only the issue identifier. End every commit with the model's `Co-Authored-By:` trailer.

Verify through a Sonnet agent: `./gradlew build --console=plain`, confirming test names or task results scroll past. Add tests for pure logic, with fixtures written for the test, never copied from a private target.

**Make the change checkable from the command line.** Every change ships with a way to see it in `extractor trace`, `extractor branches` or the export, so an agent can confirm it without reading the source. Update the reference doc the change touches in the same branch: `docs/facts.md`, `docs/export.md` or `docs/models.md`. If the change alters traces or branch trees, regenerate the public goldens with `bin/altitude-golden` and explain each diff in the hand-off.

If the branch touches the viewer (`prototypes/stack/`), add or update a Playwright check there that performs the changed interaction in a real browser and reads back the result. A committed check runs against a Magellan X export and names only Magellan X classes.

## 3. Review loop

Before the first review run, review until clean:

1. Spawn a fresh Opus reviewer. Give it only the worktree path, the diff range (`main...HEAD`, or the base branch), and the issue's requirements — not your reasoning. It runs `/code-review` and reports findings. Never review inline.
2. Triage the findings yourself. Have a sub-agent fix the real ones, then re-test.
3. Spawn a *new* reviewer and repeat. Stop when a round finds nothing real. After three rounds, surface what is left to the user instead of looping.

## 4. Review run and manual review

### Pick the review target

The review target is a Gradle project on this machine that the user wants to see Altitude's output for. Read it from `~/.config/altitude/review-target.env`, which lives outside every checkout:

```sh
ALTITUDE_TARGET=/absolute/path/to/the/gradle/root
ALTITUDE_TARGET_NAME=short-name
ALTITUDE_TARGET_ARGS=""   # optional extra arguments for bin/altitude-manifest
```

If the file is missing, ask the user which local project to use, and offer Magellan X as the option that is always available: `git clone https://github.com/ryanmoelter/magellanx ~/Development/magellanx`, name `magellanx`. Write their answer to the file. Never write the target's name or path into this repository.

### Run it

A Sonnet verifier works in the media folder `~/Library/Caches/Altitude-agent/PLUME-<n>/`, outside the checkout:

1. **Manifest.** `bin/altitude-manifest "$ALTITUDE_TARGET" <media>/manifest $ALTITUDE_TARGET_ARGS`. Reuse an existing manifest when the target's `HEAD` hasn't moved and the branch doesn't touch `gradle/` or `manifest/`. The export runs Gradle in the target's checkout and writes only to its build directories.
2. **Facts and export.** `./gradlew :extractor:installDist`, then `extractor facts --manifest <media>/manifest/manifest.json --out <media>/facts` and `extractor export --facts <media>/facts --out <media>/export --target "$ALTITUDE_TARGET_NAME"`.
3. **Viewer.** Copy `prototypes/stack/` without `node_modules/` to `<media>/viewer/` (`rsync -a --exclude node_modules`), and build `altitude-stack.html` there from `<media>/export`, following `prototypes/stack/README.md`. Run `node check.js altitude-stack.html`. Never build it inside the checkout.
4. **Drive the viewer.** If the branch touches the viewer, drive the built page headlessly with Playwright: load it, perform the issue's interaction, and read back the result from the DOM. Write scripts that name the review target's classes in `<media>/checks/`, never in the checkout. Run them with `NODE_PATH=<worktree>/prototypes/stack/node_modules`; if that folder is missing, run `npm ci` in `prototypes/stack/` first. Save a screenshot of each changed behavior to `<media>/shots/`, with names that say what each one shows. Also run the branch's committed Playwright checks against a Magellan X export, made the same way into `<media>/magellanx/` when Magellan X isn't the review target. If the verifier can't reach a step, it reports what is missing; an implementer adds it, and the verifier runs again before the user is asked to review.
5. **Baseline.** If the change should alter the output, repeat steps 2 and 3 for the merge base, in a detached worktree at `<media>/base-src` (`git worktree add --detach <media>/base-src $(git merge-base main HEAD)`), into `<media>/base-export` and `<media>/base-viewer`. Report the changes in the export's counts, and the trace or branch output for what the issue is about.
6. Open the viewer with `open <media>/viewer/altitude-stack.html`, then send `command -v plume >/dev/null && plume notify "Ready to review" "PLUME-<n>"`.

If a step fails on the target for a reason unrelated to the branch, the verifier reports it verbatim and reruns on Magellan X, so the user still has something to review.

Tell the user the viewer is open, list what is in the media folder, and give a short checklist of what to look at in the viewer and the trace output. Iterate on their feedback: a sub-agent edits, the verifier reruns from the step the edit affects. Skip the review loop between iterations. Rebase onto `main` when asked. If the user waives manual review, note it and move on.

## 5. Final review

Once the user is happy, run one more fresh reviewer over the whole diff. Fix and re-test anything real; rerun the review run for a quick look if the fixes changed the output.

## 6. Land

Only after the user approves. Check signatures first — `git log --format='%G? %h %s' main..HEAD | grep -v '^[GU]'` must print nothing — and re-sign any offender while it is still one branch deep. Then take the first path that applies:

1. **PR, only when the user asks for one.** Use the `open-pr` skill. The issue stays In Progress.
2. **Otherwise, merge into `main`.** Rebase onto `main` and re-run `./gradlew build`. Then, in the primary checkout, confirm it is on `main` and clean — if it is not, stop and ask, because another agent may own it. Run `git merge --no-ff -S <branch>`, push, and confirm `git rev-list --count main...origin/main` is 0. Watch the CI run for the pushed commit (`gh run watch`); report a failure verbatim. Mark the issue Done through `roadmap`; the user's approval of the merge is the confirmation.

## 7. Clean up

- `ExitWorktree` with `action: keep`, then `wt delete <name>`.
- Delete the branch once its content has landed: `git diff <branch>..main --stat` must be empty. A re-signed cherry-pick reads as unmerged to `git branch --merged`.
- Remove the baseline worktree, if there is one, with `git worktree remove <media>/base-src`.
- Delete the media folder `~/Library/Caches/Altitude-agent/PLUME-<n>/`. It holds the target's code as data and has no use once the change lands.
- Report what landed and where. For anything deferred, ask before creating an issue, and take its fields from the user.

## Gotchas

- An `isolation: "worktree"` agent forks from `origin/main`, not your branch. Have it run `git checkout -B <branch-for-it> <your branch>` first, or have it work in your worktree instead.
- `bin/altitude-manifest` picks the target's JDK from its `.sdkmanrc`. Altitude itself needs JDK 21.
- The viewer loads three.js and d3 from cdnjs, so a Playwright run needs the network. If the page renders blank, check for a failed library load before suspecting the branch.
- `reduce9.py` refuses an export whose files have different `meta.exportId` values. Rerun the export rather than mixing files from two runs.
