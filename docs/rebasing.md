# Rebasing onto an upstream release

`main` is an upstream release tag plus one squashed commit per merged pull request.

1. **Find both bases.** Fetch `upstream` with its tags. The new base is the tag the maintainer named, otherwise
   upstream's latest release; the old base is `git describe --tags --abbrev=0 main`. Done when both resolve locally.
2. **Rebase on a branch.** From `main`, create `rebase/<new-tag>` and run `git rebase --onto <new-tag> <old-tag>`.
   Resolve each conflict so the AAPS+ change survives with the smallest upstream edit. Drop a stack commit only when
   the new release contains its change. Done when `git range-diff <old-tag>..main <new-tag>..HEAD` shows every stack
   commit kept with its intent or dropped for that reason.
3. **Keep upstream's agent setup out.** Resolve modify/delete conflicts on `CLAUDE.md` and `.claude/` as deletions,
   and delete what upstream added there since the old tag, in the stack commit that removed the rest. Done when
   `git ls-files CLAUDE.md .claude` prints nothing.
4. **Check the documents.** Done when every upstream path, Gradle task and symbol that `AGENTS.md` and `docs/` name
   still exists, or is corrected in the stack commit that owns the document.
5. **Run CI on the branch.** Push it and run `gh workflow run "AAPS+ CI" --ref rebase/<new-tag>`. Fix a failure in the
   stack commit that caused it. Done when the run is green.
6. **Replace `main`.** Its ruleset blocks force-pushes: ask the maintainer to switch it off, run
   `git push --force-with-lease origin rebase/<new-tag>:main`, and ask them to switch it back on. Done when
   `origin/main` is the rebased head, the ruleset is active and the branch is deleted.
7. **Disable upstream's new workflows.** Done when `gh workflow list --all` shows `AAPS+ CI` as the only active one.
