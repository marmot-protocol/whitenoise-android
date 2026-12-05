# Contributing to White Noise Android

Start with [README.md](README.md) for setup and [AGENTS.md](AGENTS.md) for the repository’s change rules.
The [task guide](.agents/README.md) helps you pick the right instructions for intake, validation and review.
You can follow it in a browser or any editor without installing an agent or subscribing to a model provider.

Check the issue and open PRs for existing work. Base ordinary changes on `develop` and open the PR against `develop`.
Describe what users can verify. Link the issue and the checks for your actual revision. Include relevant invariant coverage,
translations for English changes, and manual cases and screenshots where required.

GitHub runs Android CI. Ask a maintainer for project-board changes you cannot make. If a signed preview is needed,
share the PR link and exact candidate commit. The [CI policy](docs/ci-request-policy.md#request-preview-apks-when-needed)
requires a reviewed PR branch in this repository. For a fork, ask the maintainer whether to prepare an internal
candidate. Leave signing material and private logs outside the repository.
