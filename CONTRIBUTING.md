# Contribution workflow

Create issue from backlog ID; branch `feature/DG-xxx-short-name` or `fix/DG-xxx-short-name`. Keep changes small and commit messages descriptive. PR includes problem, requirement IDs, approach/alternatives, test evidence, security/operational impact, migration and rollback notes, known limitations, learning questions. Review domain invariants, transactions, concurrency, resource usage, error handling, contracts, tests and sensitive data. Before merging, require explicit owner review or documented standing pre-approval and passing applicable checks. Use synthetic data. Report vulnerabilities privately to owner rather than publishing exploit details.

## Main branch

Open pull requests from ticket branches into `main`. Apply this rule manually unless equivalent GitHub branch protection is configured and verified. For M01 backend changes, run `scripts/verify-backend.ps1` from a clean checkout of the PR head and record the commit and result on the pull request. For documentation-only changes, record the applicable local checks.

## Standing PR pre-approval

The owner pre-approves private DocGrid pull requests that meet all of the following conditions.

- The entire diff is a mechanical change to existing explanatory documentation. For example, a line-ending normalization preserves all text and Markdown structure, or a formatting change yields identical rendered content and anchors under the same renderer.
- A reproducible comparison proves the change preserves meaning. Changes to code, requirements, contracts, dependencies, configuration, migrations, operational instructions, CI, security, licensing, the backlog, milestone gates or this policy require explicit owner review.
- All applicable checks pass for the exact PR head. A missing, skipped or failed applicable check leaves approval pending, including CI that was expected to run but failed to start.

Record the head commit and verification commands or results on the PR as **Pre-approved under the standing policy**. Re-evaluate after any new commit. This record describes the owner's standing authorization. A formal GitHub review follows GitHub's reviewer rules, and merging still requires merge authorization.

## Review notes

Keep one review note per ticket and link it from the issue or pull request. Use the issue or PR itself for short notes. Link to existing design documents, contracts, ADRs and test evidence when they already contain the detail.

| Checkpoint | What readers should be able to review |
|---|---|
| Scope | The problem, ticket and requirement IDs, acceptance criteria and open questions. |
| Design | The proposed change, the alternatives considered and why one was selected. Use a component, data-flow or sequence diagram when it clarifies a boundary or failure path. |
| Implementation and verification | What changed, how to reproduce the checks, the exact commit and observed results. Distinguish passing, failing and unrun checks. |
| Review and decision | Specific feedback requested, decisions made, unresolved issues and the next milestone gate if applicable. |

### Outside feedback

For material approved for public release, prepare a standalone note with enough context for someone outside the project. State what is implemented and what is proposed. Share only the approved scope and review the final text, diagrams, links and attachments for private code, data, credentials or internal details.

End each public note with one or two concrete review questions and link to the [public DocGrid Issues](https://github.com/SalilHarit/DocGrid/issues) for feedback. Record actionable feedback and the resulting decision in the ticket's review note. Apply changes to scope, contracts or architecture through the project's existing review process.

## Hosted backend CI

Backend-affecting pull requests require clean-checkout local verification and successful hosted Backend CI for the current PR head.

Failed, cancelled, missing or superseded required checks are insufficient for approval.

After an approved merge, verify the resulting main revision through hosted CI.

CI does not replace architecture review, owner approval or existing contribution rules.

Workflow changes remain outside standing approval for mechanical documentation changes.

Use synthetic fixtures. Never publish production credentials, customer documents or sensitive diagnostics in CI artifacts.
