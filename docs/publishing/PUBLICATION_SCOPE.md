# Public distribution scope

This repository publishes the application source, deterministic tests, reusable runtime contracts and user guides. Local device experiment records, task batches, scores, plots, traces and analysis reports are not distributed.

The publication was prepared in a separate checkout. Original local research sources, frozen prompt snapshots, APKs and results were preserved.

## Public prompt configuration

Public request profiles use a nonfunctional example address. The default app profile has an empty service address. Users provide their own configuration in the app.

Historical bundle identifiers are retained for runtime compatibility. Public manifest hashes were recomputed to cover the sanitized configuration and its method reference; they are **not** the hashes of the original private experimental snapshots. Agent and Planner instructions, action tools, coordinate conventions and Harness control logic were not revised by this sanitization. Integrity checks validate this public snapshot, not byte identity with historical local experiments.

## Release identities

| Edition | Application ID | Signing |
| --- | --- | --- |
| Standard | `org.mobileharness.app.release` | Existing long-term release certificate |
| Public deployment measurement | `org.mobileharness.app.deployment.public` | Same long-term release certificate, independent application ID |

The existing debug-signed `org.mobileharness.app` and `org.mobileharness.app.deployment` installations are retained. Public releases do not upgrade, uninstall or migrate them. Configuration and records remain separate; enable only one service at a time.

The public APKs have no preconfigured model account and contain no experimental records. Signing remains local; private signing files and recovery backups never enter Git or Release assets.

## Maintainer checks

CI verifies public prompt integrity, tracked sensitive files, offline Python tests, Android debug tests and the deployment test suite. It builds unsigned public candidates without release credentials. Signed binaries are built locally with `tools/Invoke-ReleaseBuild.ps1 -IncludeDeployment` and independently inspected before publishing.

README files focus on installation and use. Machine-specific configuration, signing credentials and local experiment evidence are excluded from public commits.
