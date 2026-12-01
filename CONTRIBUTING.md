# Contribution workflow

Create issue from backlog ID; branch `feature/DG-xxx-short-name` or `fix/DG-xxx-short-name`. Keep changes small and commit messages descriptive. PR includes problem, requirement IDs, approach/alternatives, test evidence, security/operational impact, migration and rollback notes, known limitations, learning questions. Review domain invariants, transactions, concurrency, resource usage, error handling, contracts, tests and sensitive data. Before merging, require explicit owner review or documented standing pre-approval and passing applicable checks. Use synthetic data. Report vulnerabilities privately to owner rather than publishing exploit details.

## Main branch

Open pull requests from ticket branches into `main`. Apply this rule manually while GitHub branch protection is unavailable on the private repository. For documentation-only changes before CI is available, include the local check results in the pull request. Require passing CI once DG-005 makes it available.

## Standing PR pre-approval

The owner pre-approves private DocGrid pull requests that meet all of the following conditions.

- The entire diff is a mechanical change to existing explanatory documentation. For example, a line-ending normalization preserves all text and Markdown structure, or a formatting change yields identical rendered content and anchors under the same renderer.
- A reproducible comparison proves the change preserves meaning. Changes to code, requirements, contracts, dependencies, configuration, migrations, operational instructions, CI, security, licensing, the backlog, milestone gates or this policy require explicit owner review.
- All applicable checks pass for the exact PR head. A missing, skipped or failed applicable check leaves approval pending, including CI that was expected to run but failed to start.

Record the head commit and verification commands or results on the PR as **Pre-approved under the standing policy**. Re-evaluate after any new commit. This record describes the owner's standing authorization. A formal GitHub review follows GitHub's reviewer rules, and merging still requires merge authorization.
