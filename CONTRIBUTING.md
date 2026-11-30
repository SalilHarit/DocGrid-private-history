# Contribution workflow

Create issue from backlog ID; branch `feature/DG-xxx-short-name` or `fix/DG-xxx-short-name`. Keep changes small and commit messages descriptive. PR includes problem, requirement IDs, approach/alternatives, test evidence, security/operational impact, migration and rollback notes, known limitations, learning questions. Review domain invariants, transactions, concurrency, resource usage, error handling, contracts, tests and sensitive data. Merge only after the owner reviews the pull request and applicable checks pass. Use synthetic data. Report vulnerabilities privately to owner rather than publishing exploit details.

## Main branch

Open pull requests from ticket branches into `main`. Apply this rule manually while GitHub branch protection is unavailable on the private repository. For documentation-only changes before CI is available, include the local check results in the pull request. Require passing CI once DG-005 makes it available.
